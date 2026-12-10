"""Resume the user's direct-flash request for the reviewed 1.4.6 receiver fix."""
from pathlib import Path
import hashlib
import json
import shutil
import struct
import subprocess
import sys
import time
import zlib
import serial

ROOT = Path(__file__).resolve().parents[1]
BUILD = ROOT / "amapnavi185/build-navfix-candidate"
RELEASE = ROOT / "release/navigation-clock-fix-20261127"
IMAGE = BUILD / "amapnavi185.ino.bin"
SHA = "bcfa6d705fbfeb8d2900435e9926b8518c73238ba857b33817d23819a7057a50"
PREVIOUS = ROOT / "release/traffic-pilot-20261124-candidate/NaviRelay-185-1.4.5-pilot.bin"
PREVIOUS_SHA = "4eeff37124559694e7638b3d176f7e227bf58af3d681d42c4a05131ed141962c"
PORT = "COM18"
OFFSET = 0x10000


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def run(name, args):
    cmd = [sys.executable, "-m", "esptool", "--chip", "esp32s3", "--port", PORT,
           "--baud", "460800", "--before", "default-reset", "--after", "hard-reset"] + args
    result = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace")
    output = result.stdout + result.stderr
    (RELEASE / (name + ".log")).write_text(output, encoding="utf-8")
    print(output, flush=True)
    if result.returncode:
        raise RuntimeError(f"{name} failed, code {result.returncode}")
    return output


def boot_capture():
    port = serial.Serial(port=None, baudrate=115200, timeout=0.2)
    port.dtr = False
    port.rts = False
    port.port = PORT
    data = bytearray()
    try:
        port.open()
        deadline = time.monotonic() + 15
        while time.monotonic() < deadline:
            data.extend(port.read(port.in_waiting or 1))
    finally:
        if port.is_open:
            port.close()
    return data.decode("utf-8", "replace")


def main():
    RELEASE.mkdir(exist_ok=True)
    if sha(IMAGE) != SHA or sha(PREVIOUS) != PREVIOUS_SHA:
        raise RuntimeError("The reviewed artifacts have changed")
    validation = json.loads((BUILD / "validation.json").read_text(encoding="utf-8-sig"))
    # Retain the independent validation together with exactly the reviewed image.
    shutil.copyfile(BUILD / "validation.json", RELEASE / "build-validation.json")
    shutil.copyfile(IMAGE, RELEASE / "NaviRelay-185-1.4.6-navfix.bin")
    run("partition-read", ["read-flash", "0x8000", "0x1000", str(RELEASE / "partition-table-before.bin")])
    table = (RELEASE / "partition-table-before.bin").read_bytes()
    entries = []
    verified_table = False
    for pos in range(0, len(table), 32):
        entry = table[pos:pos + 32]
        if entry[:2] == b"\xeb\xeb":
            verified_table = hashlib.md5(table[:pos]).digest() == entry[16:32]
            break
        if entry[:2] != b"\xaa\x50":
            break
        _, kind, subtype, offset, size, label, flags = struct.unpack("<HBBII16sI", entry)
        entries.append(dict(type=kind, subtype=subtype, offset=offset, size=size,
                            label=label.split(b"\0")[0].decode(), flags=flags))
    app0 = next(p for p in entries if p["type"] == 0 and p["subtype"] == 16)
    ota = next(p for p in entries if p["type"] == 1 and p["subtype"] == 0)
    if not verified_table or app0["offset"] != OFFSET or app0["size"] != 0x300000:
        raise RuntimeError("Actual partition differs from the authorized target")
    if IMAGE.stat().st_size > app0["size"]:
        raise RuntimeError("Image does not fit ota_0")
    run("ota-selection-read", ["read-flash", hex(ota["offset"]), hex(ota["size"]), str(RELEASE / "otadata-before.bin")])
    ota_bytes = (RELEASE / "otadata-before.bin").read_bytes()
    sequences = []
    for pos in (0, 0x1000):
        seq, = struct.unpack_from("<I", ota_bytes, pos)
        crc, = struct.unpack_from("<I", ota_bytes, pos + 28)
        if seq not in (0, 0xffffffff) and zlib.crc32(struct.pack("<I", seq), 0xffffffff) & 0xffffffff == crc:
            sequences.append(seq)
    if not sequences or (max(sequences) - 1) % 2 != 0:
        raise RuntimeError("Boot selection is not ota_0; no write performed")
    before = run("previous-app-verify", ["verify-flash", hex(OFFSET), str(PREVIOUS)])
    if "Verification successful" not in before:
        raise RuntimeError("Current app does not match the confirmed previous version")
    shutil.copyfile(PREVIOUS, RELEASE / "verified-rollback-1.4.5-pilot.bin")
    end = OFFSET + IMAGE.stat().st_size - 1
    print(f"AUTHORIZED WRITE: {PORT}, ota_0/app0, 0x{OFFSET:x}..0x{end:x}, "
          f"{IMAGE.stat().st_size:,} bytes; other partitions unchanged.", flush=True)
    run("write-application", ["write-flash", "--flash-mode", "keep", "--flash-freq", "keep",
                              "--flash-size", "keep", hex(OFFSET), str(IMAGE)])
    after = run("independent-verify-flash", ["verify-flash", hex(OFFSET), str(IMAGE)])
    boot = boot_capture()
    (RELEASE / "receiver-boot.log").write_text(boot, encoding="utf-8")
    report = dict(date="2026-11-27", port=PORT, user_direct_flash_authorized=True,
                  application="1.4.6-navfix", bytes=IMAGE.stat().st_size, sha256=SHA,
                  address=hex(OFFSET), image_end_inclusive=hex(end),
                  erase_sector_end_inclusive=hex(((end + 4096) // 4096) * 4096 - 1),
                  partition_table_md5_verified=verified_table, active_ota_slot=0,
                  other_partitions_written=False, previous_app_verified=True,
                  independent_verify_flash="Verification successful" in after,
                  version_in_boot="receiver v1.4.6-navfix" in boot,
                  lcd_ready="[LCD] display ready" in boot,
                  ble_advertising="[BLE] adv start=1" in boot,
                  ble_connected="[BLE] app connected" in boot,
                  panic=any(s in boot for s in ("Guru Meditation", "panic'ed", "abort() was called")),
                  live_navigation_page_confirmed="data=1 hold=1 page=1" in boot)
    (RELEASE / "deployment.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print(boot, flush=True)
    print(json.dumps(report, ensure_ascii=False, indent=2), flush=True)
    if not report["independent_verify_flash"] or not report["version_in_boot"] or report["panic"]:
        raise RuntimeError("Post-flash verification needs follow-up; see retained report")


if __name__ == "__main__":
    main()
