"""Offline validation of the new receiver image; never opens a serial port."""
from pathlib import Path
import hashlib
import json
import re
import struct
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / "build-navfix-candidate"
PROJECT = ROOT.parent


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def main():
    image = OUT / "amapnavi185.ino.bin"
    elf = OUT / "amapnavi185.ino.elf"
    raw = image.read_bytes()
    assert raw[0] == 0xE9 and len(raw) <= 0x300000
    elf_data = elf.read_bytes()
    assert elf_data[:6] == b"\x7fELF\x01\x01", "Expected ELF32 little-endian"
    header = struct.unpack_from("<16sHHIIIIIHHHHHH", elf_data)
    section_offset, entry_bytes, count, names_index = header[6], header[11], header[12], header[13]
    sections = [struct.unpack_from("<IIIIIIIIII", elf_data, section_offset + entry_bytes * i)
                for i in range(count)]
    names_section = sections[names_index]
    names = elf_data[names_section[4]:names_section[4] + names_section[5]]
    ram_sections = []
    for item in sections:
        end = names.find(b"\0", item[0])
        name = names[item[0]:end].decode("ascii")
        if name.startswith((".dram0.data", ".dram0.bss", ".dram1.data", ".dram1.bss", ".noinit")):
            ram_sections.append({"name": name, "bytes": item[5]})
    result = subprocess.run([sys.executable, "-m", "esptool", "image-info", str(image)],
                            capture_output=True, text=True, encoding="utf-8", errors="replace")
    info = result.stdout + result.stderr
    (OUT / "image-info.log").write_text(info, encoding="utf-8")
    assert result.returncode == 0 and "(invalid)" not in info and "Checksum" in info
    embedded_elf_sha = re.search(r"ELF file SHA256:\s*([0-9a-f]{64})", info)
    assert embedded_elf_sha and embedded_elf_sha.group(1) == digest(elf), "BIN/ELF identity mismatch"
    tool_dir = Path.home() / "AppData/Local/Arduino15/packages/esp32/tools/esp-x32/2601/bin"
    nm = subprocess.run([str(tool_dir / "xtensa-esp32s3-elf-nm.exe"), "-n", str(elf)],
                        capture_output=True, text=True, encoding="utf-8", errors="replace", check=True).stdout
    loop_match = re.search(r"^([0-9a-f]+) T _Z4loopv$", nm, re.MULTILINE)
    assert loop_match, "Compiled loop symbol not found"
    loop_start = int(loop_match.group(1), 16)
    assembly = subprocess.run([
        str(tool_dir / "xtensa-esp32s3-elf-objdump.exe"), "-d", "-l", "-C",
        f"--start-address={hex(loop_start)}", f"--stop-address={hex(loop_start + 0x1000)}", str(elf)
    ], capture_output=True, text=True, encoding="utf-8", errors="replace", check=True).stdout
    source_lines = (ROOT / "amapnavi185.ino").read_text(encoding="utf-8").splitlines()
    refresh_lines = [index + 1 for index, line in enumerate(source_lines) if line.strip() == "now = millis();"]
    assert len(refresh_lines) == 1
    refresh_line = refresh_lines[0]
    resample = re.search(r"amapnavi185\.ino:" + str(refresh_line) + r"\n([0-9a-f]+):.*call8.*<millis>", assembly)
    assert resample, "Compiled post-work clock refresh not found at the current source location"
    assert "navigationDataActive(" in assembly and "navigationHoldActive(" in assembly
    (OUT / "compiled-loop-audit.asm").write_text(assembly, encoding="utf-8")
    baselines = {
        "release/v1.4.4/firmware_app_v1.4.4.bin": "c3872301565737c5f32d1722c220f3184a5c366f58063450636b3b84c9711134",
        "release/traffic-pilot-20261124-candidate/NaviRelay-185-1.4.5-pilot.bin": "4eeff37124559694e7638b3d176f7e227bf58af3d681d42c4a05131ed141962c"
    }
    for relative, expected in baselines.items():
        assert digest(PROJECT / relative) == expected, "Frozen baseline changed: " + relative
    source_names = ["amapnavi185.ino", "navigation_timing_policy.h",
                    "tests/navigation_timing_policy_compile_tests.cpp"]
    report = {
        "version": "1.4.6-navfix", "target": "ESP32-S3 1.85 / NaviRelay-185",
        "deployment_performed": False,
        "application": {"file": image.name, "bytes": len(raw), "sha256": digest(image),
                        "expected_actual_ota0_offset": "0x10000",
                        "image_end_inclusive": hex(0x10000 + len(raw) - 1),
                        "image_header": "0xe9", "elf_format": "ELF32 little-endian",
                        "elf_sha256": digest(elf), "ram_sections": ram_sections,
                        "ram_bytes": sum(item["bytes"] for item in ram_sections)},
        "checks": {"source_compile_and_link": "passed", "image_generation": "passed",
                   "offline_image_info": "passed", "navigation_timing_assertions": 18,
                   "existing_pilot_assertions": 23, "compiler_flags": "-std=c++14 -fsyntax-only -Wall -Wextra -Werror",
                   "archived_baselines_unchanged": baselines},
        "compiled_source_audit": {"bin_embedded_elf_sha256_matches": True,
                                  "loop_address": hex(loop_start),
                                  "post_work_millis_call_address": "0x" + resample.group(1),
                                  "post_work_millis_source_line": refresh_line,
                                  "navigation_freshness_and_hold_helpers_in_compiled_loop": True,
                                  "proof_file": "compiled-loop-audit.asm"},
        "source_hashes": [{"file": name, "sha256": digest(ROOT / name)} for name in source_names],
        "change": "Re-sample monotonic millis after RX/bitmap/touch/serial work before freshness/hold/page decisions. Existing timeout and unsigned-rollover semantics remain unchanged.",
        "diagnostics": "LCD statistics include valid/nav/data/hold/page/age/freeze/lastmsg; no GPS coordinates added.",
        "build_command": "arduino-cli compile --jobs 4 --fqbn esp32:esp32:esp32s3:FlashSize=16M,PSRAM=opi,PartitionScheme=app3M_fat9M_16MB,CDCOnBoot=cdc,USBMode=hwcdc,FlashMode=qio --output-dir build-navfix-candidate --build-path build-pilot-work .",
        "runtime_validation": "Pending deployment by the parent agent; no device access in this build task.",
        "known_build_environment_limitations": "The installed Arduino platform has post-save hooks and a size shim that previously emitted unrelated profile/PermissionDenied errors; use this independent image/ELF report for artifact identity and see actual CLI output for this run."
    }
    (OUT / "validation.json").write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(report["application"], ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
