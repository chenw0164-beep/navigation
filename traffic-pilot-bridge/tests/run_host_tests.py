"""Offline JVM tests of the actual helper sources with explicit Android/SDK mocks."""
from pathlib import Path
import json
import os
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
JAVA = Path("C:/JDK17/bin/java.exe")
JAVAC = JAVA.with_name("javac.exe")


def main():
    out_root = ROOT / "build"
    out_root.mkdir(exist_ok=True)
    out = Path(tempfile.mkdtemp(prefix="host-tests-", dir=out_root))
    # Existing IPC/lifecycle suite stays focused. Android settings/notification
    # helpers compile against the real SDK in the APK build and have separate checks.
    sources = [ROOT/"src/com/navhud/trafficpilot/LocalBridge.java", ROOT/"src/com/navhud/trafficpilot/SharedFileLease.java",
               ROOT/"src/com/navhud/trafficpilot/BridgePayload.java", ROOT/"src/com/navhud/trafficpilot/SharedFilePayload.java",
               ROOT/"src/com/navhud/trafficpilot/RouteSyncPayload.java", ROOT/"src/com/navhud/trafficpilot/LoopbackExport.java"]
    sources += sorted((ROOT / "tests/host").rglob("*.java"))
    sources += sorted((ROOT / "compile-stubs/com/xlsyn/light/bean").glob("*.java"))
    compile_result = subprocess.run([str(JAVAC), "-encoding", "UTF-8", "--release", "8", "-Xlint:all", "-Werror",
                                     "-d", str(out), *map(str, sources)],
                                    capture_output=True, text=True, encoding="utf-8", errors="replace", check=True)
    result = subprocess.run([str(JAVA), "-ea", "-cp", str(out), "TestBridge"],
                            capture_output=True, text=True, check=True, timeout=20)
    vectors = {}
    assertions = 0
    for line in result.stdout.splitlines():
        if line.startswith("VECTOR\t"):
            _, name, payload = line.split("\t", 2)
            value = json.loads(payload)
            assert set(value) == {"v", "sent_elapsed_ms", "sent_wall_ms", "sdk_status",
                                  "source_last_req_ms", "cross"}
            if value["cross"] is not None:
                assert set(value["cross"]) == {"lon_e7", "lat_e7", "dist_m", "in_angle", "phases", "spd_limit_kph"}
                assert len(value["cross"]["phases"]) <= 4
            vectors[name] = value
        elif line.startswith("ASSERTIONS\t"):
            assertions = int(line.split("\t")[1])
    assert assertions >= 47 and len(vectors) == 11
    report = {"passed": True, "assertions": assertions, "vectors": vectors,
              "runtime": "Host JVM with explicit mock Android scheduler, Context and vendor SDK",
              "limitations": ["Not Android ART/device execution", "No backend or service authorization test",
                              "Signature broadcast enforcement is checked by source and APK certificates separately"]}
    target = ROOT / "host-test-report-v4.json"
    target.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({"passed": True, "assertions": assertions, "vectors": len(vectors), "report": str(target)}))


if __name__ == "__main__":
    main()
