"""Resume packaging from a hash-bound, already-decoded primary DEX work directory.

This avoids repeating APK decoding when Windows rejects a tool process launch.
It uses a separate output/report, so a normal build can run independently.
No device or network operation is performed.
"""
from pathlib import Path
import argparse
import json
import os
import re
import tempfile
import zipfile
import build_bridge as b


def main(argv=None):
    parser=argparse.ArgumentParser()
    parser.add_argument("--primary-work",type=Path,required=True)
    args=parser.parse_args(argv)
    primary=args.primary_work.resolve()
    assert primary.is_relative_to((b.ROOT/"build").resolve()) and primary != (b.ROOT/"build").resolve()
    assert b.sha(b.BASE.read_bytes()) == b.BASE_SHA
    with zipfile.ZipFile(b.BASE) as source:
        assert b.sha((primary/"baseline.dex").read_bytes()) == b.sha(source.read("classes.dex"))
        assert (primary/"AndroidManifest.xml").read_bytes() == b.patch_manifest(source.read("AndroidManifest.xml"))
    hook=(primary/"decoded/smali/l3/a.smali").read_text(encoding="utf-8")
    assert hook.count(b.BRIDGE+"->onSdkInit") == 1 and hook.count(b.BRIDGE+"->stop") == 2
    work=Path(tempfile.mkdtemp(prefix="finish-",dir=b.ROOT/"build"))
    print("Work directory: "+str(work),flush=True)
    cp=str(primary/"tool-classes")+os.pathsep+str(b.APKTOOL)
    verify=b.run(work,"verify-original-classes",b.JAVA,"-cp",cp,"DexBridgeTool","verify",primary/"baseline.dex",primary/"classes.dex",*b.ALLOWED_CLASSES)
    stubs=work/"stub-classes";stubs.mkdir()
    b.run(work,"compile-stubs",b.JAVAC,"--release","8","-Xlint:all,-options","-Werror","-d",stubs,
          *sorted((b.ROOT/"compile-stubs").rglob("*.java")))
    classes=work/"helper-classes";classes.mkdir()
    b.run(work,"compile-helpers",b.JAVAC,"-encoding","UTF-8","-source","8","-target","8","-Xlint:all,-options,-deprecation","-Werror",
          "-g:source,lines","-cp",str(b.ANDROID)+os.pathsep+str(stubs),"-d",classes,
          *sorted((b.ROOT/"src").rglob("*.java")))
    jar=work/"helper.jar"
    with zipfile.ZipFile(jar,"w") as z:
        for file in sorted(classes.rglob("*.class")):z.writestr(file.relative_to(classes).as_posix(),file.read_bytes())
    dex=work/"helper-dex";dex.mkdir()
    b.run(work,"d8-helpers",b.JAVA,"-cp",b.BT/"lib/d8.jar","com.android.tools.r8.D8","--min-api","21",
          "--lib",b.ANDROID,"--classpath",stubs,"--output",dex,jar)
    types=b.run(work,"verify-helper-classes",b.JAVA,"-cp",cp,"DexBridgeTool","classes",dex/"classes.dex")
    assert all(line.startswith("Lcom/navhud/trafficpilot/") for line in types.splitlines() if line)
    replacements={"AndroidManifest.xml":(primary/"AndroidManifest.xml").read_bytes(),"classes.dex":(primary/"classes.dex").read_bytes()}
    unsigned=work/"unsigned.apk"
    with zipfile.ZipFile(b.BASE) as original,zipfile.ZipFile(unsigned,"w") as output:
        for info in original.infolist():
            if not b.is_signature(info.filename):output.writestr(info,replacements.get(info.filename,original.read(info.filename)))
        info=zipfile.ZipInfo("classes2.dex",(1980,1,1,0,0,0));info.compress_type=zipfile.ZIP_STORED
        output.writestr(info,(dex/"classes.dex").read_bytes())
    aligned=work/"aligned.apk"
    b.run(work,"zipalign",b.BT/"zipalign.exe","-P","16","4",unsigned,aligned)
    (b.ROOT/"dist").mkdir(exist_ok=True)
    signed=b.ROOT/f"dist/RedGreenPilot-{b.BASE_VERSION}-LocalBridge-{b.BRIDGE_REVISION}-resumed.apk"
    b.run(work,"sign",b.JAVA,"-jar",b.BT/"lib/apksigner.jar","sign","--ks",b.KEYSTORE,
          "--ks-key-alias","androiddebugkey","--ks-pass","pass:android","--key-pass","pass:android",
          "--v1-signing-enabled","true","--v2-signing-enabled","true","--v3-signing-enabled","true","--out",signed,aligned)
    signature=b.run(work,"independent-signature-verify",b.JAVA,"-jar",b.BT/"lib/apksigner.jar","verify","--verbose","--print-certs",signed)
    b.run(work,"independent-alignment-verify",b.BT/"zipalign.exe","-c","-P","16","4",signed)
    perms=b.run(work,"manifest-permissions",b.BT/"aapt2.exe","dump","permissions",signed)
    assert "name='"+b.PERMISSION+"'" in perms
    badging=b.run(work,"manifest-badging",b.BT/"aapt2.exe","dump","badging",signed)
    assert "name='com.mojoxing.light'" in badging and f"versionName='{b.BASE_VERSION}'" in badging
    changed=[];unchanged=[]
    with zipfile.ZipFile(b.BASE) as original,zipfile.ZipFile(signed) as candidate:
        for name in original.namelist():
            if b.is_signature(name):continue
            row={"entry":name,"before_sha256":b.sha(original.read(name)),"after_sha256":b.sha(candidate.read(name))}
            (changed if row["before_sha256"]!=row["after_sha256"] else unchanged).append(row)
        assert {r["entry"] for r in changed} == {"AndroidManifest.xml","classes.dex"}
        assert {n for n in candidate.namelist() if n not in original.namelist() and not b.is_signature(n)} == {"classes2.dex"}
        changed.append({"entry":"classes2.dex","before_sha256":None,"after_sha256":b.sha(candidate.read("classes2.dex"))})
    report={"candidate":str(signed),"candidate_sha256":b.sha(signed.read_bytes()),"base_sha256":b.BASE_SHA,
        "package":"com.mojoxing.light","version_name":b.BASE_VERSION,"variant":f"LocalBridge-{b.BRIDGE_REVISION}",
        "signer_certificate_sha256":re.search(r"Signer #1 certificate SHA-256 digest: ([0-9a-f]+)",signature).group(1),
        "primary_work_directory":str(primary),"work_directory":str(work),"mutations":changed,
        "unchanged_entry_count":len(unchanged),"unchanged_entries":unchanged,
        "original_class_verification":verify.strip(),"added_helper_class_descriptors":types.splitlines(),
        "checks":{"aapt2_manifest":True,"original_class_normalized_equivalence":True,"zip_payload_allowlist":True,
                  "independent_signature_verify":True,"independent_zipalign_verify":True},
        "manifest_change":"Signature bridge permission plus protected BackgroundSettingsActivity; stock background/battery permissions preserved","runtime_tested":False,"installed":False,
        "limitations":["Vendor SDK may reject changed signing certificate; no authentication bypass performed.",
                       "Not installed or tested in Android ART/on road; scheduler tests use explicit mocks.",
                       "Original app process, original SDK and OS background/Doze constraints still apply."]}
    (b.ROOT/f"resumed-build-report-{b.BASE_VERSION}-{b.BRIDGE_REVISION}.json").write_text(json.dumps(report,ensure_ascii=False,indent=2)+"\n",encoding="utf-8")
    print(json.dumps({k:report[k] for k in ("candidate","candidate_sha256","signer_certificate_sha256","unchanged_entry_count")},ensure_ascii=False))


if __name__ == "__main__":main()
