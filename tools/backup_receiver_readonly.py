"""Read the connected receiver flash without writing nonvolatile storage.

Use one outstanding 4 KiB packet to avoid native-USB overruns seen with
esptool's default window of 64 packets. Protocol and transport are esptool's;
this changes only the read request's flow-control window, not the stub.
ROM command reads are the default because this receiver's USB streaming can
stall. On success the loader remains running for separate verify-flash.
"""
import argparse
import hashlib
import json
import struct
import time
from datetime import datetime, timezone
from pathlib import Path

import esptool
from esptool import cmds


def read_bounded(esp, address, size):
    if not esp.IS_STUB:
        return esp.read_flash_slow(address, size, None)
    esp.check_command("read flash", esp.ESP_CMDS["READ_FLASH"],
                      struct.pack("<IIII", address, size, esp.FLASH_SECTOR_SIZE, 1))
    data = bytearray()
    while len(data) < size:
        esp._port.timeout = 5
        packet = esp.read()
        if len(packet) != min(esp.FLASH_SECTOR_SIZE, size - len(data)):
            raise RuntimeError(f"Invalid packet length {len(packet)} at {address + len(data):#x}")
        data.extend(packet)
        esp.write(struct.pack("<I", len(data)))
    digest = esp.read()
    if len(digest) != 16 or hashlib.md5(data).digest() != digest:
        raise RuntimeError(f"Transfer digest mismatch at {address:#x}")
    return bytes(data)


def save_report(path, report):
    path.write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", required=True)
    parser.add_argument("--out", required=True, type=Path)
    parser.add_argument("--size", type=lambda value: int(value, 0), default=0x1000000)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--rom", dest="rom", action="store_true", default=True,
                      help="Use ROM 64-byte reads, avoiding USB streaming (default)")
    mode.add_argument("--stream-stub", dest="rom", action="store_false",
                      help="Experimental RAM-stub stream; may stall on native USB")
    args = parser.parse_args()
    args.out.mkdir(parents=True, exist_ok=True)
    image_path = args.out / "receiver-full-flash.bin"
    if image_path.exists():
        raise RuntimeError("Backup already exists; refusing to overwrite it")
    report_path = args.out / "receiver-read-report.json"
    report = {"started_utc": datetime.now(timezone.utc).isoformat(),
              "port": args.port, "flash_written": False, "flash_erased": False,
              "ram_stub_loaded": False, "complete": False, "chunks": [],
              "range_start": "0x0", "requested_bytes": args.size,
              "read_method": "ROM 64-byte commands" if args.rom else "stub bounded stream",
              "flow_control_packets": 1 if not args.rom else None, "chunk_bytes": 0x40000}
    save_report(report_path, report)
    esp = None
    try:
        print(f"READ ONLY {args.port}: 0x00000000-0x{args.size - 1:08x}", flush=True)
        esp = esptool.detect_chip(args.port, connect_mode="usb-reset")
        report["chip"] = esp.CHIP_NAME
        if esp.CHIP_NAME != "ESP32-S3":
            raise RuntimeError("Connected receiver is not ESP32-S3")
        report["mac"] = ":".join(f"{v:02x}" for v in esp.read_mac())
        if not args.rom:
            esp = esp.run_stub()
            report["ram_stub_loaded"] = True
        cmds.attach_flash(esp)
        flash_id = esp.flash_id()
        detected_size = 1 << ((flash_id >> 16) & 0xff)
        report["flash_id"] = hex(flash_id)
        report["detected_flash_bytes"] = detected_size
        if args.size != detected_size:
            raise RuntimeError(f"Requested/detected flash size mismatch {args.size}/{detected_size}")
        esp.flash_set_parameters(detected_size)
        started = time.monotonic()
        with image_path.open("xb") as output:
            for address in range(0, args.size, 0x40000):
                size = min(0x40000, args.size - address)
                payload = read_bounded(esp, address, size)
                local_md5 = hashlib.md5(payload).hexdigest()
                chip_md5 = esp.flash_md5sum(address, size).lower()
                if local_md5 != chip_md5:
                    raise RuntimeError(f"Independent chip MD5 mismatch at {address:#x}")
                output.write(payload)
                output.flush()
                report["chunks"].append({"offset": hex(address), "bytes": size,
                                         "sha256": hashlib.sha256(payload).hexdigest(),
                                         "md5": local_md5, "chip_md5": chip_md5})
                report["read_bytes"] = address + size
                save_report(report_path, report)
                print(f"Read and chip-MD5 verified {address + size:,}/{args.size:,} bytes "
                      f"({time.monotonic() - started:.1f}s)", flush=True)
        payload = image_path.read_bytes()
        if len(payload) != args.size:
            raise RuntimeError("Full image length mismatch")
        report["sha256"] = hashlib.sha256(payload).hexdigest()
        report["md5"] = hashlib.md5(payload).hexdigest()
        report["chip_full_md5"] = esp.flash_md5sum(0, args.size).lower()
        if report["md5"] != report["chip_full_md5"]:
            raise RuntimeError("Full-image chip MD5 mismatch")
        report["complete"] = True
        report["finished_utc"] = datetime.now(timezone.utc).isoformat()
        report["left_in_bootloader_for_independent_verify"] = True
        print(f"COMPLETE {len(payload):,} bytes SHA256 {report['sha256']}", flush=True)
    except Exception as exc:
        report["error"] = str(exc)
        raise
    finally:
        save_report(report_path, report)
        if esp is not None:
            esp._port.close()


if __name__ == "__main__":
    main()
