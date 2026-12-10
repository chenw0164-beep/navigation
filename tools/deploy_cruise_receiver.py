"""Deploy the explicitly approved 2026-11-29 cruise application only.

Actual ota_0@0x10000 is the user-authorized exception for this image.
Every esptool process and result is archived; no other partitions are written.
"""
import argparse
import hashlib
import json
import struct
import subprocess
import sys
import time
import zlib
from datetime import datetime, timezone
from pathlib import Path

import serial
from finalize_preflash_backup import parse_partitions

ROOT = Path(__file__).resolve().parents[1]
RELEASE = ROOT / "release/cruise-1.5.0-20261129-candidate"
OUT = RELEASE / "deployment-20261129"
BACKUP = ROOT / "backups/20261129-before-cruise-1.5.0"
IMAGE = RELEASE / "NaviRelay-185-1.5.0-cruise.bin"
SHA = "362f6dd3ec87e2f426c9e2a2d147d5be675634b0bae73e41e8a829a975b3d43b"
SIZE = 1162416
OFFSET = 0x10000


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def capture(port, seconds):
    link = serial.Serial(port=None, baudrate=115200, timeout=0.1)
    link.dtr = False
    link.rts = False
    link.port = port
    data = bytearray()
    try:
        link.open()
        until = time.monotonic() + seconds
        while time.monotonic() < until:
            data.extend(link.read(link.in_waiting or 1))
    finally:
        link.close()
    return data.decode("utf-8", errors="replace")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", required=True)
    args = parser.parse_args()
    OUT.mkdir(parents=True, exist_ok=True)
    result_path = OUT / "receiver-deployment.json"
    if result_path.exists():
        raise RuntimeError("Existing deployment result; review it before another attempt")
    report = {"started_utc": datetime.now(timezone.utc).isoformat(), "port": args.port,
              "version": "1.5.0-cruise", "user_authorized_actual_offset": True,
              "offset": hex(OFFSET), "bytes": SIZE, "sha256": SHA,
              "end_inclusive": hex(OFFSET + SIZE - 1), "erase_sector_end": "0x12bfff",
              "other_partitions_written": False, "steps": [], "complete": False}

    def save():
        result_path.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")

    def tool(name, command, before="no-reset", after="no-reset", stub=False, timeout=60):
        cmd = [sys.executable, "-m", "esptool", "--chip", "esp32s3", "--port", args.port,
               "--before", before, "--after", after]
        if not stub:
            cmd.append("--no-stub")
        cmd += command
        print(f"{name}: {subprocess.list2cmdline(cmd)}", flush=True)
        proc = subprocess.run(cmd, capture_output=True, timeout=timeout)
        output = (proc.stdout + proc.stderr).decode("utf-8", errors="replace")
        (OUT / f"{name}.log").write_text(output, encoding="utf-8")
        report["steps"].append({"name": name, "returncode": proc.returncode,
                                "log": f"{name}.log", "command": cmd})
        save()
        if proc.returncode:
            raise RuntimeError(f"{name} failed with exit {proc.returncode}")
        return output

    try:
        if IMAGE.stat().st_size != SIZE or digest(IMAGE) != SHA:
            raise RuntimeError("Approved candidate changed")
        backup = json.loads((BACKUP / "backup-manifest.json").read_text(encoding="utf-8"))
        full = BACKUP / backup["receiver"]["full_flash"]["file"]
        if (backup.get("overall_verified") is not True or full.stat().st_size != 0x1000000
                or digest(full) != backup["receiver"]["full_flash"]["sha256"]):
            raise RuntimeError("Verified full backup unavailable or changed")
        rollback = BACKUP / "receiver/rollback-app-1.4.6-navfix.bin"
        if digest(rollback) != "bcfa6d705fbfeb8d2900435e9926b8518c73238ba857b33817d23819a7057a50":
            raise RuntimeError("Physical rollback application changed")
        save()
        before_path = OUT / "metadata-immediately-before-write.bin"
        tool("metadata-before-write", ["read-flash", "0x8000", "0x8000", str(before_path),
                                       "--no-progress"], before="usb-reset")
        raw = before_path.read_bytes()
        if len(raw) != 0x8000:
            raise RuntimeError("Incomplete metadata read")
        table = parse_partitions(raw[:0x1000])
        app = next(p for p in table["entries"] if p["type"] == 0 and p["subtype"] == 0x10)
        if app["offset"] != OFFSET or SIZE > app["size"]:
            raise RuntimeError("Actual application layout does not match the approval")
        valid = []
        for pos in (0x6000, 0x7000):
            entry = raw[pos:pos + 32]
            seq = struct.unpack_from("<I", entry)[0]
            state = struct.unpack_from("<I", entry, 24)[0]
            crc = struct.unpack_from("<I", entry, 28)[0]
            if (0 < seq < 0xffffffff and state not in (3, 4)
                    and crc == (zlib.crc32(entry[:4], 0xffffffff) & 0xffffffff)):
                valid.append(seq)
        if not valid or (max(valid) - 1) % 2 != 0:
            raise RuntimeError("ota_0 is not the currently selected OTA slot")
        report["partition_table_md5_verified"] = True
        baseline = tool("rollback-immediately-before-write",
                        ["verify-flash", hex(OFFSET), str(rollback)])
        if "Verification successful (digest matched)." not in baseline:
            raise RuntimeError("Current application is not the backed-up rollback")
        print(f"USER AUTHORIZED WRITE: {args.port}, ota_0, {OFFSET:#x}.."
              f"{OFFSET + SIZE - 1:#x}, {SIZE:,} bytes; sector end 0x12bfff", flush=True)
        tool("write-application", ["write-flash", "--flash-mode", "keep", "--flash-freq", "keep",
                                    "--flash-size", "keep", hex(OFFSET), str(IMAGE)],
             after="no-reset-stub", stub=True)
        report["application_written"] = True
        verify = tool("independent-verify-flash", ["verify-flash", hex(OFFSET), str(IMAGE)],
                      after="no-reset-stub", stub=True)
        if "Verification successful (digest matched)." not in verify:
            raise RuntimeError("Independent application verification missing")
        report["independent_verify_flash"] = True
        after_path = OUT / "metadata-immediately-after-write.bin"
        tool("metadata-after-write", ["read-flash", "0x8000", "0x8000", str(after_path),
                                      "--no-progress"], before="usb-reset")
        if after_path.read_bytes() != raw:
            raise RuntimeError("Partition table/NVS/otadata changed during programming")
        report["metadata_0x8000_0xffff_unchanged"] = True
        tool("resume-application", ["read-mac"], after="hard-reset")
        boot = capture(args.port, 15)
        (OUT / "receiver-boot.log").write_text(boot, encoding="utf-8")
        report.update({"version_in_boot": "receiver v1.5.0-cruise" in boot,
                       "lcd_ready": "[LCD] display ready" in boot,
                       "ble_advertising": "[BLE] adv start=1" in boot,
                       "ble_connected": "[BLE] app connected" in boot,
                       "panic": any(s in boot for s in ("Guru Meditation", "panic'ed", "abort() was called"))})
        if not report["version_in_boot"] or not report["lcd_ready"] or report["panic"]:
            raise RuntimeError("Application did not boot cleanly; inspect boot log")
        report["complete"] = True
        report["finished_utc"] = datetime.now(timezone.utc).isoformat()
        print(json.dumps({k: v for k, v in report.items() if k != "steps"}), flush=True)
    except Exception as exc:
        report["error"] = str(exc)
        raise
    finally:
        save()


if __name__ == "__main__":
    main()
