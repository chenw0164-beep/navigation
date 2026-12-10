"""Validate and organize an already-read receiver/phone backup, offline only.

No serial, ADB, esptool, install, erase or flash operation is performed here.
Exit 0 means every offline check and the separate verify-flash evidence passed.
Exit 2 means the snapshot is valid but independent verify-flash is pending.
"""
import argparse
import hashlib
import json
import struct
from datetime import datetime, timezone
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
FLASH_BYTES = 0x1000000
EXPECTED_PARTITIONS = (
    ("nvs", 1, 2, 0x9000, 0x5000),
    ("otadata", 1, 0, 0xE000, 0x2000),
    ("app0", 0, 0x10, 0x10000, 0x300000),
    ("app1", 0, 0x11, 0x310000, 0x300000),
    ("ffat", 1, 0x81, 0x610000, 0x9E0000),
    ("coredump", 1, 3, 0xFF0000, 0x10000),
)
REGIONS = (
    ("bootloader-region.bin", 0, 0x8000),
    ("partition-table.bin", 0x8000, 0x1000),
    ("nvs.bin", 0x9000, 0x5000),
    ("otadata.bin", 0xE000, 0x2000),
    ("ota0-slot.bin", 0x10000, 0x300000),
    ("ota1-slot.bin", 0x310000, 0x300000),
    ("ffat.bin", 0x610000, 0x9E0000),
    ("coredump.bin", 0xFF0000, 0x10000),
)


def digest(data, algorithm="sha256"):
    return hashlib.new(algorithm, data).hexdigest()


def read_json(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def relative(path, backup):
    return path.resolve().relative_to(backup.resolve()).as_posix()


def file_record(path, data, backup):
    return {"file": relative(path, backup), "bytes": len(data),
            "sha256": digest(data)}


def save_bytes(path, data):
    """Never silently replace a different earlier backup artifact."""
    path.parent.mkdir(parents=True, exist_ok=True)
    if path.exists():
        if path.read_bytes() != data:
            raise ValueError(f"Existing output differs; refusing replacement: {path}")
    else:
        with path.open("xb") as output:
            output.write(data)


def parse_partitions(table):
    entries = []
    md5_record = None
    for position in range(0, len(table), 32):
        record = table[position:position + 32]
        magic = struct.unpack_from("<H", record)[0]
        if magic == 0xEBEB:
            if record[2:16] != b"\xff" * 14:
                raise ValueError("Malformed partition MD5 record")
            expected = record[16:32].hex()
            actual = digest(table[:position], "md5")
            if expected != actual:
                raise ValueError("Physical partition-table MD5 mismatch")
            md5_record = {"offset_in_table": hex(position), "md5": actual,
                          "verified": True}
            break
        if magic == 0xFFFF:
            break
        if magic != 0x50AA:
            raise ValueError(f"Invalid partition record at {position:#x}")
        _, kind, subtype, offset, size, label, flags = struct.unpack("<HBBII16sI", record)
        entries.append({"label": label.split(b"\0", 1)[0].decode("ascii"),
                        "type": kind, "subtype": subtype, "offset": offset,
                        "size": size, "flags": flags})
    if md5_record is None:
        raise ValueError("Physical partition table has no verified MD5 record")
    actual_layout = tuple((entry["label"], entry["type"], entry["subtype"],
                           entry["offset"], entry["size"]) for entry in entries)
    if actual_layout != EXPECTED_PARTITIONS:
        raise ValueError("Physical partition layout differs from this extraction plan")
    return {"offset": "0x8000", "bytes": len(table), "entries": entries,
            "checksum": md5_record}


def validate_snapshot(backup):
    receiver = backup / "receiver"
    report = read_json(receiver / "receiver-read-report.json")
    if report.get("complete") is not True:
        raise ValueError("Receiver read is incomplete; cannot finalize")
    if report.get("flash_written") is not False or report.get("flash_erased") is not False:
        raise ValueError("Read report does not identify a read-only operation")
    if report.get("requested_bytes") != FLASH_BYTES or report.get("read_bytes") != FLASH_BYTES:
        raise ValueError("Read report does not cover exactly 16 MiB")
    image_path = receiver / "receiver-full-flash.bin"
    image = image_path.read_bytes()
    if len(image) != FLASH_BYTES:
        raise ValueError("Actual receiver snapshot length is not 16 MiB")
    sha256, md5 = digest(image), digest(image, "md5")
    if sha256 != report.get("sha256") or md5 != report.get("md5"):
        raise ValueError("Snapshot file does not match the read report")
    if md5 != report.get("chip_full_md5"):
        raise ValueError("Snapshot does not match full-chip MD5 from the read session")
    position = 0
    for chunk in report.get("chunks", []):
        address = int(chunk["offset"], 0)
        size = chunk["bytes"]
        if address != position or not isinstance(size, int) or size <= 0:
            raise ValueError("Read chunk list is not contiguous")
        payload = image[address:address + size]
        if len(payload) != size or digest(payload) != chunk["sha256"]:
            raise ValueError(f"Chunk SHA-256 mismatch at {address:#x}")
        if digest(payload, "md5") != chunk["md5"] or chunk["md5"] != chunk["chip_md5"]:
            raise ValueError(f"Chunk chip MD5 mismatch at {address:#x}")
        position += size
    if position != FLASH_BYTES:
        raise ValueError("Validated chunks do not cover the full snapshot")
    table = parse_partitions(image[0x8000:0x9000])
    return image_path, image, report, table


def validate_phone(backup):
    manifest_path = backup / "phone" / "backup-manifest.json"
    report = read_json(manifest_path)
    if report.get("all_apk_backups_verified") is not True:
        raise ValueError("Phone APK backup is not marked verified")
    packages = report.get("packages", [])
    if {package["package"] for package in packages} != {
        "com.example.myapplication", "com.mojoxing.light"
    } or len(packages) != 2:
        raise ValueError("Phone backup is missing a target package")
    records = []
    for package in packages:
        if not package.get("files"):
            raise ValueError("Phone package has no APK backup")
        files = []
        for item in package["files"]:
            path = Path(item["file"])
            relative(path, backup)  # Reject artifacts outside this backup folder.
            payload = path.read_bytes()
            actual = digest(payload)
            if (len(payload) != item["bytes"] or actual != item["sha256"]
                    or actual != item.get("device_sha256")):
                raise ValueError(f"Local/device APK backup hash mismatch: {package['package']}")
            files.append(file_record(path, payload, backup))
        prefs = dict(package.get("shared_prefs", {}))
        if prefs.get("backed_up"):
            path = Path(prefs["file"])
            payload = path.read_bytes()
            if len(payload) != prefs["bytes"] or digest(payload) != prefs["sha256"]:
                raise ValueError("Phone shared_prefs backup hash mismatch")
            prefs["file"] = relative(path, backup)
        records.append({"package": package["package"],
                        "version_name": package.get("version_name"),
                        "version_code": package.get("version_code"),
                        "apk_files": files, "shared_prefs": prefs})
    return {"serial": report.get("serial"), "device": report.get("device"),
            "source_manifest": relative(manifest_path, backup), "packages": records,
            "apk_backups_verified": True, "full_private_app_data_backup": False}


def validate_independent_verify(path, image, backup):
    if not path.exists():
        return {"verified": False, "status": "pending", "report": relative(path, backup)}
    report = read_json(path)
    code = report.get("returncode", report.get("exit_code", report.get("code")))
    success = report.get("success") is True and type(code) is int and code == 0
    # The independent report must identify this exact full snapshot, not an old app.
    exact_image = (report.get("bytes") == len(image)
                   and report.get("sha256") == digest(image)
                   and report.get("address") in (0, "0x0", "0x00000000"))
    log_value = report.get("log")
    log_path = Path(log_value) if log_value else None
    if log_path is not None and not log_path.is_absolute():
        log_path = backup / log_path
    log = log_path.read_text(encoding="utf-8-sig", errors="replace") if log_path else ""
    log_ok = "Verification successful (digest matched)." in log
    if log_path:
        relative(log_path, backup)
    verified = success and exact_image and log_ok
    if not verified:
        raise ValueError("Independent verify-flash evidence is missing, failed, or for a different image")
    return {"verified": True, "status": "passed", "report": relative(path, backup),
            "log": relative(log_path, backup), "bytes": len(image), "address": "0x0",
            "sha256": digest(image), "returncode": code}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--backup", type=Path,
                        default=ROOT / "backups" / "20261129-before-cruise-1.5.0")
    parser.add_argument("--verify-report", type=Path)
    args = parser.parse_args()
    backup = args.backup.resolve()
    image_path, image, read_report, table = validate_snapshot(backup)
    phone = validate_phone(backup)
    verify_path = (args.verify_report.resolve() if args.verify_report else
                   backup / "receiver-independent-verify.json")
    independent = validate_independent_verify(verify_path, image, backup)
    runtime_path = backup / "receiver-after-backup-check.json"
    runtime = read_json(runtime_path) if runtime_path.exists() else {"checked": False}
    regions = []
    for name, offset, size in REGIONS:
        path = backup / "receiver" / "regions" / name
        payload = image[offset:offset + size]
        save_bytes(path, payload)
        record = file_record(path, payload, backup)
        record.update({"offset": hex(offset), "end_inclusive": hex(offset + size - 1),
                       "source": "extracted from current physical receiver snapshot"})
        regions.append(record)
    archived_path = ROOT / "release" / "navigation-clock-fix-20261127" / "NaviRelay-185-1.4.6-navfix.bin"
    rollback = {"matched_known_release": False, "version": "unknown"}
    if archived_path.exists():
        archived = archived_path.read_bytes()
        actual = image[0x10000:0x10000 + 1160384]
        if (len(archived) == 1160384
                and digest(archived) == "bcfa6d705fbfeb8d2900435e9926b8518c73238ba857b33817d23819a7057a50"
                and actual == archived):
            path = backup / "receiver" / "rollback-app-1.4.6-navfix.bin"
            save_bytes(path, actual)
            rollback = file_record(path, actual, backup)
            rollback.update({"matched_known_release": True, "version": "1.4.6-navfix",
                             "offset": "0x10000", "end_inclusive": "0x12b4bf",
                             "source": "bytes extracted from this physical snapshot; archive compared only"})
    manifest = {
        "created_utc": datetime.now(timezone.utc).isoformat(),
        "overall_verified": independent["verified"],
        "status": "verified" if independent["verified"] else "independent_verify_pending",
        "flash_written": False, "flash_erased": False,
        "candidate_deployed_by_backup": False,
        "after_backup_runtime": runtime,
        "receiver": {"port": read_report["port"], "chip": read_report["chip"],
                     "mac": read_report["mac"], "range_start": "0x0",
                     "range_end_inclusive": "0xffffff", "full_flash": file_record(image_path, image, backup),
                     "snapshot_verified": True, "read_method": read_report.get("read_method"),
                     "chip_full_md5": read_report["chip_full_md5"],
                     "read_report": "receiver/receiver-read-report.json",
                     "independent_verify_flash": independent,
                     "partition_table": table, "regions": regions, "rollback_app": rollback},
        "phone": phone,
        "limitations": [
            "APK and available shared_prefs are backed up; private databases, files, accounts and bridge login state are not a full backup.",
            "A backup does not authorize a full-chip erase or restore; restoration must use the actual target layout and current authorization.",
            "This offline finalizer neither accesses devices nor deploys the cruise candidate."
        ],
    }
    (backup / "backup-manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8")
    state = "已通过" if independent["verified"] else "待执行（尚不能宣称所有校验完成）"
    version = "1.4.6-navfix，实际读取的应用与已发布镜像逐字节相同" if rollback["matched_known_release"] else "未匹配到已知发布镜像，以完整物理备份为准"
    text = f"""# 升级前当前设备备份

备份来源为当前接收端 {read_report['port']}（{read_report['chip']}）与手机 {phone['serial']}。本流程没有安装 APK、写入 Flash 或擦除 Flash，巡航候选未由本备份流程部署。

- 接收端实际完整读取：16,777,216 字节（16 MiB），地址 `0x00000000–0x00FFFFFF`。
- 整份镜像：`receiver/receiver-full-flash.bin`。
- 整份镜像 SHA-256：`{digest(image)}`。
- 分块与整份芯片端 MD5：已匹配；独立 `verify-flash`：{state}。
- 当前应用：{version}。
- 备份后运行检查：{'已恢复原固件并确认启动、LCD和蓝牙日志' if runtime.get('restored_original_app') else '详见 receiver-after-backup-check.json（如存在）'}。
- 分区表 MD5 已验证；`receiver/regions/` 保存 bootloader 区域、分区表、NVS、otadata、两个 OTA 槽、ffat 与 coredump 的原始数据。
- 整体清单：`backup-manifest.json`；读取原始证据：`receiver/receiver-read-report.json`。

## 手机备份范围

`phone/` 保存 Navigation 和红绿灯领航本地桥接的现有安装包，APK SHA-256 与手机端原文件一致。Navigation 可读的 shared_prefs 已另存。

APK 不是 APP 私有数据的完整备份：本备份不包含全部数据库、私有文件或账号数据；桥接 APP 的私有数据与登录状态未能通过非 root 权限读取，不能保证恢复其登录状态。

## 恢复时使用

如果仅回退应用且当前分区布局一致，可使用已提取的实际应用回退镜像（如清单中存在 `receiver/rollback-app-1.4.6-navfix.bin`），其原始地址为 `0x10000`。整份镜像和分区副本保留用于审查与按需恢复；本说明不自动执行恢复，也不授予全片擦除许可。

实际恢复前必须重新确认目标接收端、实际分区和本次授权，展示写入范围；写后独立校验并检查启动日志。不要把此接收端的配置分区写到另一台设备。
"""
    (backup / "README.md").write_text(text, encoding="utf-8")
    print(json.dumps({"manifest": str(backup / "backup-manifest.json"),
                      "overall_verified": manifest["overall_verified"],
                      "full_flash_bytes": len(image), "sha256": digest(image),
                      "known_app": rollback["version"]}, ensure_ascii=False))
    return 0 if manifest["overall_verified"] else 2


if __name__ == "__main__":
    raise SystemExit(main())
