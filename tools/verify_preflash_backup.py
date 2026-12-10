"""Independently verify a completed receiver snapshot without writing Flash.

This tool validates the local snapshot before opening the recorded serial port.
The esptool child process performs only verify-flash, uses the ROM loader, and
requests no reset before or after verification. It does not resume the app.
"""
import argparse
import hashlib
import json
import os
import subprocess
import sys
from datetime import datetime, timezone
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
FLASH_BYTES = 0x1000000
SUCCESS_MESSAGE = "Verification successful (digest matched)."


def utc_now():
    return datetime.now(timezone.utc).isoformat()


def validate_snapshot(backup):
    report_path = backup / "receiver" / "receiver-read-report.json"
    image_path = backup / "receiver" / "receiver-full-flash.bin"
    report = json.loads(report_path.read_text(encoding="utf-8-sig"))
    if report.get("complete") is not True:
        raise ValueError("Receiver read report is not complete; serial access refused")
    if report.get("chip") != "ESP32-S3":
        raise ValueError("Receiver read report is not for ESP32-S3")
    if report.get("range_start") not in (0, "0x0", "0x00000000"):
        raise ValueError("Receiver snapshot must start at address 0x0")
    for field in ("requested_bytes", "detected_flash_bytes", "read_bytes"):
        if report.get(field) != FLASH_BYTES:
            raise ValueError(f"Receiver report {field} must be {FLASH_BYTES}")
    if image_path.stat().st_size != FLASH_BYTES:
        raise ValueError("Receiver snapshot is not a complete 16 MiB image")
    payload = image_path.read_bytes()
    if len(payload) != FLASH_BYTES:
        raise ValueError("Receiver snapshot size changed while reading")
    sha256 = hashlib.sha256(payload).hexdigest()
    md5 = hashlib.md5(payload).hexdigest()
    if sha256 != report.get("sha256"):
        raise ValueError("Receiver snapshot SHA-256 does not match its read report")
    if md5 != report.get("md5") or md5 != report.get("chip_full_md5"):
        raise ValueError("Receiver snapshot MD5 does not match the recorded chip MD5")
    port = report.get("port")
    if not isinstance(port, str) or not port.strip() or port.startswith("-"):
        raise ValueError("Receiver read report has no valid serial port")
    return image_path, port, sha256, md5


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--backup", type=Path,
                        default=ROOT / "backups" / "20261129-before-cruise-1.5.0")
    parser.add_argument("--timeout", type=float, default=60,
                        help="esptool process timeout in seconds, at most 60")
    args = parser.parse_args()
    if not 0 < args.timeout <= 60:
        parser.error("--timeout must be greater than zero and at most 60 seconds")
    backup = args.backup.resolve()
    if not backup.is_dir():
        parser.error("The backup directory does not exist")
    log_path = backup / "receiver-independent-verify.log"
    result_path = backup / "receiver-independent-verify.json"
    if log_path.exists() or result_path.exists():
        parser.error("Independent verification evidence already exists; refusing to overwrite")
    result = {
        "started_utc": utc_now(), "success": False, "returncode": None,
        "address": "0x0", "bytes": FLASH_BYTES, "sha256": None,
        "log": log_path.name, "process_attempted": False,
        "process_started": False, "timed_out": False,
        "timeout_seconds": args.timeout,
        "flash_written": False, "flash_erased": False,
        "requested_before": "no-reset", "requested_after": "no-reset",
        "stub_loaded": False,
    }
    output = ""
    try:
        image_path, port, sha256, md5 = validate_snapshot(backup)
        result.update({"port": port, "sha256": sha256, "md5": md5,
                       "image": str(image_path.relative_to(backup)),
                       "local_snapshot_verified_before_serial_access": True})
        command = [sys.executable, "-m", "esptool", "--chip", "esp32s3",
                   "--port", port, "--before", "no-reset", "--after", "no-reset",
                   "--no-stub", "verify-flash", "0x0", str(image_path)]
        result["command"] = command
        result["process_attempted"] = True
        process = subprocess.run(
            command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
            timeout=args.timeout, check=False, shell=False,
            env={**os.environ, "PYTHONIOENCODING": "utf-8", "NO_COLOR": "1"},
        )
        result["process_started"] = True
        result["returncode"] = process.returncode
        output = process.stdout.decode("utf-8", errors="replace")
        # The child process reads the file itself. Detect any concurrent changes
        # before attaching its verification result to the validated snapshot.
        payload = image_path.read_bytes()
        if (len(payload) != FLASH_BYTES
                or hashlib.sha256(payload).hexdigest() != sha256
                or hashlib.md5(payload).hexdigest() != md5):
            raise ValueError("Receiver snapshot changed during independent verification")
        result["success"] = (process.returncode == 0 and SUCCESS_MESSAGE in output)
        if not result["success"]:
            result["error"] = "esptool did not report a successful digest match with exit code 0"
    except subprocess.TimeoutExpired as exc:
        result["process_started"] = True
        result["timed_out"] = True
        result["error"] = "esptool exceeded the timeout and was killed without a reset command"
        partial = exc.output or b""
        output = partial.decode("utf-8", errors="replace") if isinstance(partial, bytes) else partial
    except Exception as exc:
        result["error"] = f"{type(exc).__name__}: {exc}"
    finally:
        result["finished_utc"] = utc_now()
        preamble = (
            "READ-ONLY independent receiver verify-flash\n"
            f"Started UTC: {result['started_utc']}\n"
            f"Command: {json.dumps(result.get('command'), ensure_ascii=False)}\n"
            "Requested before/after: no-reset/no-reset; ROM loader; no stub\n"
            f"Raw process returncode: {result['returncode']}\n"
            f"Process started: {result['process_started']}\n"
            f"Timed out: {result['timed_out']}\n"
            f"Error: {result.get('error', '')}\n\n"
        )
        log_path.write_text(preamble + output, encoding="utf-8")
        result_path.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps({"success": result["success"], "returncode": result["returncode"],
                      "report": str(result_path), "log": str(log_path)}, ensure_ascii=False))
    return 0 if result["success"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
