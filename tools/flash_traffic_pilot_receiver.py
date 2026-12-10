"""Deploy only the explicitly approved COM18 ota_0 application, then verify separately."""
from pathlib import Path
import hashlib
import json
import shutil
import subprocess
import sys
import time
import serial

ROOT = Path(__file__).resolve().parents[1]
RELEASE = ROOT / "release/traffic-pilot-20261124-candidate"
DEPLOY = RELEASE / "deployment-20261124"
PORT = "COM18"
OFFSET = 0x10000
SLOT_LENGTH = 0x300000
IMAGE = RELEASE / "NaviRelay-185-1.4.5-pilot.bin"
IMAGE_SHA = "4eeff37124559694e7638b3d176f7e227bf58af3d681d42c4a05131ed141962c"
ROLLBACK = ROOT / "release/v1.4.4/firmware_app_v1.4.4.bin"
ROLLBACK_SHA = "c3872301565737c5f32d1722c220f3184a5c366f58063450636b3b84c9711134"


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def tool(name, arguments):
    command = [sys.executable, "-m", "esptool", "--chip", "esp32s3", "--port", PORT,
               "--baud", "460800", "--before", "default-reset", "--after", "hard-reset"] + arguments
    result = subprocess.run(command, capture_output=True, text=True, encoding="utf-8", errors="replace")
    output = result.stdout + result.stderr
    (DEPLOY / (name + ".log")).write_text(output, encoding="utf-8")
    print(output, flush=True)
    if result.returncode:
        raise RuntimeError(f"{name} failed with exit {result.returncode}; check its saved log")
    return output


def capture(seconds):
    link = serial.Serial(port=None, baudrate=115200, timeout=0.2)
    link.dtr = False
    link.rts = False
    link.port = PORT
    chunks = []
    try:
        link.open()
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            data = link.read(link.in_waiting or 1)
            if data:
                chunks.append(data)
    finally:
        if link.is_open:
            link.close()
    return b"".join(chunks).decode("utf-8", "replace")


def main():
    DEPLOY.mkdir(exist_ok=True)
    if digest(IMAGE) != IMAGE_SHA or digest(ROLLBACK) != ROLLBACK_SHA:
        raise RuntimeError("Candidate or rollback hash changed")
    preflight = json.loads((DEPLOY / "preflight/read-only-report.json").read_text(encoding="utf-8"))
    app0 = next(p for p in preflight["partition_table"]["entries"] if p["type"] == 0 and p["subtype"] == 16)
    if app0["offset"] != OFFSET or app0["size"] != SLOT_LENGTH or IMAGE.stat().st_size > SLOT_LENGTH:
        raise RuntimeError("Actual partition does not match the one-time user approval")
    print(f"USER APPROVED: {PORT}, ota_0/app0, image write 0x{OFFSET:x}.."
          f"0x{OFFSET + IMAGE.stat().st_size - 1:x}, {IMAGE.stat().st_size:,} bytes; "
          "partition table/NVS/otadata/other slots/filesystem remain untouched.", flush=True)
    # Full readback encountered a transport issue. Compare the complete archived
    # image using the chip's digest instead of claiming a nonexistent full dump.
    baseline_check = tool("rollback-independent-verify", ["verify-flash", hex(OFFSET), str(ROLLBACK)])
    if "Verification successful" not in baseline_check:
        raise RuntimeError("The archived rollback is not confirmed against this device")
    verified_rollback = DEPLOY / "verified-rollback-v1.4.4.bin"
    shutil.copyfile(ROLLBACK, verified_rollback)
    if digest(verified_rollback) != ROLLBACK_SHA:
        raise RuntimeError("Rollback copy verification failed")
    tool("write-application", ["write-flash", "--flash-mode", "keep", "--flash-freq", "keep",
                               "--flash-size", "keep", hex(OFFSET), str(IMAGE)])
    verification = tool("independent-verify-flash", ["verify-flash", hex(OFFSET), str(IMAGE)])
    if "Verification successful" not in verification:
        raise RuntimeError("Independent verify-flash did not confirm the application")
    boot = capture(12)
    (DEPLOY / "receiver-boot-after.log").write_text(boot, encoding="utf-8")
    boot_version = "Navigation receiver v1.4.5-pilot" in boot
    ble_ready = "[BLE] adv start=" in boot or "[BLE] app connected" in boot
    panic = any(item in boot for item in ("Guru Meditation", "panic'ed", "abort() was called", "Task watchdog got triggered"))
    report = {
        "port": PORT, "one_time_actual_address_authorized": True,
        "partition": "ota_0/app0", "offset": OFFSET, "slot_length": SLOT_LENGTH,
        "image_bytes": IMAGE.stat().st_size, "image_sha256": IMAGE_SHA,
        "write_end_inclusive": hex(OFFSET + IMAGE.stat().st_size - 1),
        "erase_sector_end_inclusive": hex(((OFFSET + IMAGE.stat().st_size + 4095) // 4096) * 4096 - 1),
        "partition_table_written": False, "nvs_written": False, "otadata_written": False,
        "other_application_or_filesystem_written": False,
        "independent_verify_flash": True,
        "rollback": {"file": str(verified_rollback), "sha256": ROLLBACK_SHA,
                     "basis": "Complete archived image independently digest-verified against the physical application before writing; not a full-device dump."},
        "boot_log": "receiver-boot-after.log", "expected_version_observed": boot_version,
        "ble_startup_observed": ble_ready, "panic_observed": panic,
        "runtime_lcd_ticks_observed": "[LCD]" in boot,
        "real_traffic_light_data_confirmed": False
    }
    (DEPLOY / "receiver-flash.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    for line in boot.splitlines():
        if any(item in line for item in ("Navigation", "[SYS]", "[BLE]", "[LCD]", "chip=")):
            print(line, flush=True)
    print(json.dumps(report, ensure_ascii=False, indent=2), flush=True)
    if not boot_version or not ble_ready or panic:
        raise RuntimeError("Flash verified, but runtime boot checks need follow-up; application was not silently declared complete")


if __name__ == "__main__":
    main()
