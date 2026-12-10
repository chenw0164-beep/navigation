"""Run the production download writer under Android's real MediaStore on a disposable emulator."""
import argparse
import json
from pathlib import Path
import subprocess
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
SDK = Path("F:/AndroidStudio/SDK")
TOOLS = SDK / "build-tools/36.1.0"
ANDROID = SDK / "platforms/android-35/android.jar"
ADB = SDK / "platform-tools/adb.exe"
PACKAGE = "com.navhud.regression.sharev7"
# The second package is only a collision fixture. It has a different UID and owns its own file.
FOREIGN = PACKAGE + ".other"
PROBE = "com.navhud.trafficpilot.DownloadProbe"
MANIFEST = '''<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="{}">
  <uses-sdk android:minSdkVersion="29" android:targetSdkVersion="30"/>
  <application android:label="Navigation download regression" android:testOnly="true"/>
  <instrumentation android:name="com.navhud.trafficpilot.DownloadProbe" android:targetPackage="{}"/>
</manifest>'''


def run(*args):
    process = subprocess.run([str(a) for a in args], capture_output=True, check=False)
    output = (process.stdout + process.stderr).decode("utf-8", "replace").strip()
    if process.returncode:
        raise RuntimeError(output)
    return output


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--emulator", required=True)
    opts = ap.parse_args()
    if not opts.emulator.startswith("emulator-") or not opts.emulator[9:].isdigit():
        raise SystemExit("Specify an Android emulator serial.")
    device = [ADB, "-s", opts.emulator]
    if run(*device, "shell", "getprop", "ro.kernel.qemu") != "1":
        raise SystemExit("Android emulator required.")
    for package in (PACKAGE, FOREIGN):
        if ("package:" + package) in run(*device, "shell", "pm", "list", "packages", package).splitlines():
            raise SystemExit("Test package present. Use a fresh emulator or remove the old fixture: " + package)
    signer = Path.home() / ".android/debug.keystore"
    if not signer.is_file():
        raise SystemExit("Missing local Android debug keystore.")
    with tempfile.TemporaryDirectory(prefix="amap-v7-regress-") as temp:
        work = Path(temp)
        classes = work / "classes"
        classes.mkdir()
        src = ROOT / "src/com/navhud/trafficpilot"
        run("C:/JDK17/bin/javac.exe", "-encoding", "UTF-8", "--release", "8", "-cp", ANDROID, "-d", classes,
            src / "PilotDownload.java", src / "SharedFileExport.java", src / "SharedFileLease.java",
            ROOT / "tests/android-download/DownloadProbe.java")
        jar = work / "classes.jar"
        with zipfile.ZipFile(jar, "w") as archive:
            for cl in classes.rglob("*.class"):
                archive.write(cl, cl.relative_to(classes).as_posix())
        run("C:/JDK17/bin/java.exe", "-cp", TOOLS / "lib/d8.jar", "com.android.tools.r8.D8",
            "--min-api", "29", "--lib", ANDROID, "--output", work, jar)
        installed = []
        try:
            for package in (FOREIGN, PACKAGE):
                manifest = work / "AndroidManifest.xml"
                manifest.write_text(MANIFEST.format(package, package), encoding="utf-8")
                apk = work / (package + ".apk")
                run(TOOLS / "aapt2.exe", "link", "--manifest", manifest, "-I", ANDROID, "-o", apk)
                with zipfile.ZipFile(apk, "a") as archive:
                    archive.write(work / "classes.dex", "classes.dex")
                aligned = work / (package + "-aligned.apk")
                run(TOOLS / "zipalign.exe", "-f", "4", apk, aligned)
                run("C:/JDK17/bin/java.exe", "-jar", TOOLS / "lib/apksigner.jar", "sign",
                    "--ks", signer, "--ks-key-alias", "androiddebugkey", "--ks-pass", "pass:android",
                    "--key-pass", "pass:android", aligned)
                run(*device, "install", "-t", aligned)
                installed.append(package)
            results = []
            # A real same-directory, same-base-name collision. Each UID must retain its own row.
            phases = [(FOREIGN, "start"), (PACKAGE, "start"), (PACKAGE, "restore"), (PACKAGE, "stopped"),
                      (FOREIGN, "restore"), (FOREIGN, "stopped")]
            for package, phase in phases:
                run(*device, "shell", "am", "force-stop", package)
                output = run(*device, "shell", "am", "instrument", "-w", "-r", "-e", "phase", phase,
                             package + "/" + PROBE)
                if "INSTRUMENTATION_RESULT: probe=PASS" not in output:
                    raise AssertionError(package + "/" + phase + ": " + output)
                results.append({"package": package, "phase": phase,
                                "evidence": [line for line in output.splitlines() if "INSTRUMENTATION_RESULT:" in line]})
            print(json.dumps({"passed": True, "emulator": opts.emulator, "runs": results}, ensure_ascii=False))
        finally:
            for package in reversed(installed):
                run(*device, "uninstall", package)


if __name__ == "__main__":
    main()
