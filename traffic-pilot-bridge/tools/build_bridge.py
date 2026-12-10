"""Reproducible offline bridge APK build. No device commands or backend access.

Original payload changes: AndroidManifest.xml (+ one uses-permission), classes.dex
(only one normalized class changes), plus the new helper-only classes2.dex.
All original non-signature native/resource/asset entries are hash-verified unchanged.
"""
from pathlib import Path
import argparse
import hashlib
import json
import os
import re
import shutil
import struct
import subprocess
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
BASE_VERSION = "3.1.0"
BRIDGE_REVISION = "v8.0"
BASE = ROOT.parent / "research/traffic-light-pilot-20261204/nav_v3.1.0_20261203_2051.apk"
BASE_SHA = "3ab9f991a0839de7a6023184d1f9f83559810eb732c44a62966dbab333f564d6"
SDK = Path("F:/AndroidStudio/SDK")
BT = SDK / "build-tools/36.1.0"
ANDROID = SDK / "platforms/android-35/android.jar"
JAVA = Path("C:/JDK17/bin/java.exe")
JAVAC = JAVA.with_name("javac.exe")
APKTOOL = Path("C:/Users/Administrator/scoop/apps/apktool/current/apktool.jar")
KEYSTORE = Path.home() / ".android/debug.keystore"
PERMISSION = "com.example.myapplication.permission.TRAFFIC_PILOT_BRIDGE"
BRIDGE = "Lcom/navhud/trafficpilot/LocalBridge;"
BACKGROUND = "Lcom/navhud/trafficpilot/BackgroundSupport;"
BACKGROUND_ACTIVITY = "com.navhud.trafficpilot.BackgroundSettingsActivity"
ALLOWED_CLASSES = ["Ll3/a;", "Lcom/xlsyn/nav/service/KeepAliveService;", "Lcom/xlsyn/nav/feature/fragment/BroadcastSettingsFragment;", "Lcom/xlsyn/nav/feature/main/MainActivity;", "Lcom/xlsyn/nav/util/c0;", "Lq3/h;", "Lo3/g;"]


def sha(data):
    return hashlib.sha256(data).hexdigest()


def run(work, name, *args):
    result = subprocess.run([str(arg) for arg in args], capture_output=True,
                            text=True, encoding="utf-8", errors="replace")
    (work / (name + ".log")).write_text(result.stdout + result.stderr, encoding="utf-8")
    if result.returncode:
        raise RuntimeError(f"{name} failed (exit {result.returncode}); see {(work / (name + '.log'))}")
    print(name + ": passed", flush=True)
    return result.stdout + result.stderr


def chunks(data):
    pos = 8
    while pos < len(data):
        kind, header, size = struct.unpack_from("<HHI", data, pos)
        if header < 8 or size < header or pos + size > len(data):
            raise ValueError("Malformed binary XML chunk")
        yield pos, kind, header, size
        pos += size
    assert pos == len(data)


def string_pool_strings(chunk):
    _, header, _ = struct.unpack_from("<HHI", chunk)
    count, styles, flags, start, style_start = struct.unpack_from("<IIIII", chunk, 8)
    offsets = struct.unpack_from("<" + "I" * count, chunk, header)
    def length(pos, utf8):
        if utf8:
            value = chunk[pos]; pos += 1
            if value & 128: value = ((value & 127) << 8) | chunk[pos]; pos += 1
        else:
            value = struct.unpack_from("<H", chunk, pos)[0]; pos += 2
            if value & 32768:
                value = ((value & 32767) << 16) | struct.unpack_from("<H", chunk, pos)[0]; pos += 2
        return value, pos
    values = []
    for offset in offsets:
        _, pos = length(start + offset, bool(flags & 256))
        if flags & 256:
            byte_len, pos = length(pos, True)
            values.append(chunk[pos:pos+byte_len].decode("utf-8"))
        else:
            char_len, pos = length(start + offset, False)
            values.append(chunk[pos:pos+char_len*2].decode("utf-16le"))
    return values


def append_string_pool(chunk, value):
    _, header, old_size = struct.unpack_from("<HHI", chunk)
    count, styles, flags, start, style_start = struct.unpack_from("<IIIII", chunk, 8)
    assert not styles, "Manifest string styles unexpectedly present"
    assert flags & 256 == 0, "Expected this pinned APK's UTF-16 manifest pool"
    raw = value.encode("utf-16le")
    assert len(raw) // 2 < 32768
    tail = struct.pack("<H", len(raw)//2) + raw + b"\0\0"
    tail += b"\0" * ((-len(tail)) % 4)
    # Existing string offsets and values remain valid. The one appended table row
    # shifts stringsStart by four bytes; the appended value is after old pool data.
    out = bytearray(chunk[:header])
    out += chunk[header:header + count*4]
    out += struct.pack("<I", old_size - start)
    out += chunk[header+count*4:]
    out += tail
    struct.pack_into("<I", out, 4, len(out))
    struct.pack_into("<I", out, 8, count+1)
    struct.pack_into("<I", out, 20, start+4)
    if style_start: struct.pack_into("<I", out, 24, style_start+4+len(tail))
    return bytes(out), count


def patch_manifest_base(data):
    assert struct.unpack_from("<HHI", data) == (3, 8, len(data))
    parts = list(chunks(data))
    pool_info = next(item for item in parts if item[1] == 1)
    p, _, _, size = pool_info
    strings = string_pool_strings(data[p:p+size])
    assert PERMISSION not in strings, "Source APK already contains bridge permission"
    pool, permission_idx = append_string_pool(data[p:p+size], PERMISSION)
    template = None
    insert_at = None
    for pos, kind, header, chunk_size in parts:
        if kind != 0x102: continue
        name = struct.unpack_from("<I", data, pos+20)[0]
        if strings[name] == "application": insert_at = pos
        attr_start, attr_size, attr_count = struct.unpack_from("<HHH", data, pos+24)
        if strings[name] == "uses-permission" and attr_count == 1 and attr_size == 20 and template is None:
            template = bytearray(data[pos:pos+chunk_size])
            at = 16 + attr_start
            assert strings[struct.unpack_from("<I", template, at+4)[0]] == "name"
            assert template[at+15] == 3
            struct.pack_into("<I", template, at+8, permission_idx)
            struct.pack_into("<I", template, at+16, permission_idx)
    assert template is not None and insert_at is not None
    end = struct.pack("<HHI", 0x103, 16, 24) + template[8:16] + template[16:24]
    out = bytearray(data[:8])
    for pos, kind, header, chunk_size in parts:
        if pos == insert_at: out += template + end
        out += pool if pos == p else data[pos:pos+chunk_size]
    struct.pack_into("<I", out, 4, len(out))
    # Reparse for structural integrity and preserved pool indices.
    parsed = list(chunks(out))
    new_pool = next(item for item in parsed if item[1] == 1)
    parsed_strings = string_pool_strings(out[new_pool[0]:new_pool[0]+new_pool[3]])
    assert parsed_strings[:-1] == strings and parsed_strings[-1] == PERMISSION
    return bytes(out)


def patch_manifest(data):
    # Original permissions already include WAKE_LOCK, battery optimization
    # exemption requests and background location. Preserve them without duplicates.
    data = patch_manifest_base(data)
    parts = list(chunks(data))
    p, _, _, size = next(item for item in parts if item[1] == 1)
    strings = string_pool_strings(data[p:p+size])
    for needed in ("android.permission.WAKE_LOCK",
                   "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS",
                   "android.permission.ACCESS_BACKGROUND_LOCATION"):
        assert needed in strings
    assert BACKGROUND_ACTIVITY not in strings
    pool, activity_idx = append_string_pool(data[p:p+size], BACKGROUND_ACTIVITY)
    android_ns = strings.index("http://schemas.android.com/apk/res/android")
    resource_map = next(item for item in parts if item[1] == 0x180)
    resources = list(struct.unpack_from("<" + "I" * ((resource_map[3]-8)//4), data, resource_map[0]+8))
    def attr_index(resource_id):
        nonlocal pool
        if resource_id in resources:
            return resources.index(resource_id)
        # The stock manifest may never use an android:permission attribute.
        # Append its name without renumbering any existing XML pool reference;
        # zero resource IDs for intervening non-attribute strings are permitted.
        assert resource_id == 0x01010006
        pool, index = append_string_pool(pool, "permission")
        resources.extend([0] * (index + 1 - len(resources)))
        resources[index] = resource_id
        return index
    attrs = [(0x01010003, activity_idx, 3, activity_idx),
             (0x01010006, strings.index(PERMISSION), 3, strings.index(PERMISSION)),
             (0x01010010, 0xffffffff, 0x12, 0xffffffff)]
    start = bytearray(struct.pack("<HHIII", 0x102, 16, 36+20*len(attrs), 1, 0xffffffff))
    start += struct.pack("<IIHHHHHH", 0xffffffff, strings.index("activity"), 20, 20, len(attrs), 0, 0, 0)
    for resource, raw, kind, value in attrs:
        start += struct.pack("<IIIHBBI", android_ns, attr_index(resource), raw, 8, 0, kind, value)
    end = struct.pack("<HHIIIII", 0x103, 16, 24, 1, 0xffffffff, 0xffffffff, strings.index("activity"))
    out = bytearray(data[:8])
    inserted = False
    for pos, kind, header, chunk_size in parts:
        if kind == 0x103 and struct.unpack_from("<I", data, pos+20)[0] == strings.index("application"):
            out += start + end
            inserted = True
        if pos == p:
            out += pool
        elif pos == resource_map[0]:
            out += struct.pack("<HHI", 0x180, 8, 8 + len(resources)*4)
            out += struct.pack("<" + "I"*len(resources), *resources)
        else:
            out += data[pos:pos+chunk_size]
    assert inserted
    struct.pack_into("<I", out, 4, len(out))
    list(chunks(out))
    return bytes(out)


def replace_method(text, signature, edit):
    pattern = re.compile(r"(?ms)^\.method " + re.escape(signature) + r"\n.*?^\.end method$")
    matches = list(pattern.finditer(text))
    assert len(matches) == 1, "Pinned lifecycle method not found exactly once"
    match = matches[0]
    return text[:match.start()] + edit(match.group(0)) + text[match.end():]


def patch_lifecycle(text):
    def init(method):
        anchor = "    sput-wide v8, Ll3/a;->e:J\n"
        assert method.count(anchor) == 1 and method.count("    return-object v1\n") == 1
        injected = ("\n    invoke-static {}, Lcom/xlsyn/nav/util/v;->d()Landroid/content/Context;\n"
                    "    move-result-object v0\n"
                    f"    invoke-static {{v1, v0}}, {BRIDGE}->onSdkInit(Ljava/lang/Boolean;Landroid/content/Context;)V\n")
        method = method.replace(anchor, anchor+injected, 1)
        assert method.count("    :catch_0\n") == 1
        return method.replace("    :catch_0\n", "    :catch_0\n"+f"    invoke-static {{}}, {BRIDGE}->stop()V\n",1)
    def destroy(method):
        anchor = "    .locals 2\n"
        assert method.count(anchor) == 1 and method.count("->nativeDestroy()V") == 1
        return method.replace(anchor, anchor+f"\n    invoke-static {{}}, {BRIDGE}->stop()V\n",1)
    text = replace_method(text, "public static j()Ljava/lang/Boolean;", init)
    text = replace_method(text, "public static k()V", destroy)
    assert text.count(BRIDGE+"->onSdkInit") == 1 and text.count(BRIDGE+"->stop") == 2
    return text


def patch_keepalive(text):
    def started(method):
        anchor = "    invoke-direct {p0}, Lcom/xlsyn/nav/service/KeepAliveService;->startWakeLockCheck()V\n"
        assert method.count(anchor) == 1
        return method.replace(anchor, anchor + "\n    invoke-static {p0}, " + BACKGROUND + "->onServiceStarted(Landroid/app/Service;)V\n")
    def stopped(method):
        anchor = "    invoke-super {p0}, Landroid/app/Service;->onDestroy()V\n"
        assert method.count(anchor) == 1
        return method.replace(anchor, "    invoke-static {p0}, " + BACKGROUND + "->onServiceDestroyed(Landroid/app/Service;)V\n\n" + anchor)
    def acquired(method):
        anchor = "    invoke-virtual {v1}, Landroid/os/PowerManager$WakeLock;->acquire()V\n"
        assert method.count(anchor) == 1
        return method.replace(anchor, anchor + "\n    invoke-static {p0, v1}, " + BACKGROUND + "->onWakeLockAcquired(Landroid/app/Service;Landroid/os/PowerManager$WakeLock;)V\n")
    text = replace_method(text, "public onStartCommand(Landroid/content/Intent;II)I", started)
    text = replace_method(text, "public onDestroy()V", stopped)
    return replace_method(text, "private acquireWakeLock()V", acquired)


def patch_settings_entry(text):
    def edit(method):
        anchor = "    return-object p2\n"
        assert method.count(anchor) == 1, "Expected the pinned settings root return exactly once"
        injected = "    invoke-static {p2}, Lcom/navhud/trafficpilot/BridgeSettingsEntry;->attach(Landroid/view/View;)V\n\n"
        return method.replace(anchor, injected + anchor, 1)
    return replace_method(text, "public t0(Landroid/view/LayoutInflater;Landroid/view/ViewGroup;Landroid/os/Bundle;)Landroid/view/View;", edit)


def patch_main_bottom_layout(text):
    def edit(method):
        anchor = "    invoke-virtual {p0}, Lcom/xlsyn/nav/feature/main/MainActivity;->r0()V\n"
        assert method.count(anchor) == 1, "Pinned original listener setup changed"
        return method.replace(anchor, anchor + "\n    invoke-static {p0}, Lcom/navhud/trafficpilot/MainLayoutAdapter;->apply(Landroid/app/Activity;)V\n", 1)
    return replace_method(text, "public onCreate(Landroid/os/Bundle;)V", edit)


def patch_phone_density(text):
    def edit(method):
        anchor = "    div-float/2addr v0, v1\n"
        assert method.count(anchor) == 1 and method.count("const/high16 v1, 0x44960000") == 1, "Pinned density formula changed"
        injected = ("\n    invoke-static {p2, v0}, Lcom/navhud/trafficpilot/MainLayoutAdapter;->resolveDisplayDensity(Landroid/util/DisplayMetrics;F)F\n"
                    "\n    move-result v0\n")
        return method.replace(anchor, anchor + injected, 1)
    return replace_method(text, "public static s(Landroid/app/Activity;Landroid/util/DisplayMetrics;Landroid/app/Application;)V", edit)


def patch_wakeup_popup(text):
    def edit(method):
        anchor = "    invoke-virtual {p1, v0}, Landroid/content/Context;->startActivity(Landroid/content/Intent;)V\n"
        assert method.count(anchor) == 1 and "wakeUpReceiver" in method, "Pinned WakeUpReceiver background startActivity changed"
        replacement = ("    invoke-static {}, Ll3/a;->q()V\n\n"
                       "    invoke-static {p1}, Ln3/l;->s(Landroid/content/Context;)V\n")
        return method.replace(anchor, replacement, 1)
    return replace_method(text, "public final c(Landroid/content/Context;I)V", edit)


def patch_location_lost_popup(text):
    def edit(method):
        anchor = "    invoke-virtual {p1, p0}, Landroid/content/Context;->startActivity(Landroid/content/Intent;)V\n"
        assert method.count(anchor) == 1 and "location_lost" in method, "Pinned LocationUtil background startActivity changed"
        replacement = ("    invoke-static {}, Ll3/a;->q()V\n\n"
                       "    invoke-static {p1}, Ln3/l;->s(Landroid/content/Context;)V\n")
        return method.replace(anchor, replacement, 1)
    return replace_method(text, "public static synthetic t(J)V", edit)


def is_signature(name):
    return name.upper() == "META-INF/MANIFEST.MF" or bool(re.match(r"^META-INF/[^/]+\.(SF|RSA|DSA|EC)$",name,re.I))


def main():
    parser=argparse.ArgumentParser()
    parser.add_argument("--base",type=Path,default=BASE)
    parser.add_argument("--resume-primary",type=Path,
                        help="Reuse an existing hash-bound primary DEX stage; independently reverify it before packaging")
    args=parser.parse_args()
    if args.resume_primary is not None:
        from finish_candidate import main as finish_main
        finish_main(["--primary-work", str(args.resume_primary)])
        return
    assert sha(args.base.read_bytes()) == BASE_SHA, "Pinned baseline APK hash mismatch"
    assert KEYSTORE.exists(), "Existing AMAP debug keystore is required; no new key is generated"
    (ROOT/"build").mkdir(exist_ok=True)
    work=Path(tempfile.mkdtemp(prefix="candidate-",dir=ROOT/"build"))
    print("Work directory: " + str(work),flush=True)
    with zipfile.ZipFile(args.base) as original:
        original_dex=original.read("classes.dex")
        assert not any(re.fullmatch(r"classes[2-9][0-9]*\.dex",n) for n in original.namelist())
        (work/"baseline.dex").write_bytes(original_dex)
        (work/"AndroidManifest.xml").write_bytes(patch_manifest(original.read("AndroidManifest.xml")))
    # --no-res retains all binary resources. This decode is for precise smali only.
    run(work,"decode",JAVA,"-jar",APKTOOL,"d","--no-res","--no-assets","--jobs","2",
        "-o",work/"decoded",args.base)
    smali=work/"decoded/smali"
    target=smali/"l3/a.smali"
    old_text=target.read_text(encoding="utf-8")
    new_text=patch_lifecycle(old_text)
    target.write_text(new_text,encoding="utf-8")
    keepalive=smali/"com/xlsyn/nav/service/KeepAliveService.smali"
    keepalive.write_text(patch_keepalive(keepalive.read_text(encoding="utf-8")),encoding="utf-8")
    settings_entry=smali/"com/xlsyn/nav/feature/fragment/BroadcastSettingsFragment.smali"
    settings_entry.write_text(patch_settings_entry(settings_entry.read_text(encoding="utf-8")),encoding="utf-8")
    main_ui=smali/"com/xlsyn/nav/feature/main/MainActivity.smali"
    main_ui.write_text(patch_main_bottom_layout(main_ui.read_text(encoding="utf-8")),encoding="utf-8")
    density_util=smali/"com/xlsyn/nav/util/c0.smali"
    density_util.write_text(patch_phone_density(density_util.read_text(encoding="utf-8")),encoding="utf-8")
    wakeup_receiver=smali/"q3/h.smali"
    wakeup_receiver.write_text(patch_wakeup_popup(wakeup_receiver.read_text(encoding="utf-8")),encoding="utf-8")
    location_util=smali/"o3/g.smali"
    location_util.write_text(patch_location_lost_popup(location_util.read_text(encoding="utf-8")),encoding="utf-8")
    assert len(re.findall(r"invoke-.*->nativeInit\(",old_text)) == 1
    assert len(re.findall(r"invoke-.*->nativeDestroy\(",old_text)) == 1
    tools=work/"tool-classes"; tools.mkdir()
    run(work,"compile-dex-tool",JAVAC,"-nowarn","-cp",APKTOOL,"-d",tools,ROOT/"tools/DexBridgeTool.java")
    cp=str(tools)+os.pathsep+str(APKTOOL)
    run(work,"assemble-primary",JAVA,"-cp",cp,"DexBridgeTool","assemble",work/"baseline.dex",smali,work/"classes.dex")
    verification=run(work,"verify-original-classes",JAVA,"-cp",cp,"DexBridgeTool","verify",work/"baseline.dex",work/"classes.dex",*ALLOWED_CLASSES)
    stub_classes=work/"stub-classes"; stub_classes.mkdir()
    run(work,"compile-stubs",JAVAC,"--release","8","-Xlint:all,-options","-Werror","-d",stub_classes,
        *sorted((ROOT/"compile-stubs").rglob("*.java")))
    helper_classes=work/"helper-classes"; helper_classes.mkdir()
    run(work,"compile-helpers",JAVAC,"-encoding","UTF-8","-source","8","-target","8","-Xlint:all,-options,-deprecation","-Werror",
        "-g:source,lines","-cp",str(ANDROID)+os.pathsep+str(stub_classes),"-d",helper_classes,
        *sorted((ROOT/"src").rglob("*.java")))
    helper_jar=work/"helper.jar"
    with zipfile.ZipFile(helper_jar,"w") as jar:
        for file in sorted(helper_classes.rglob("*.class")):
            jar.writestr(file.relative_to(helper_classes).as_posix(),file.read_bytes())
    helper_dex=work/"helper-dex"; helper_dex.mkdir()
    run(work,"d8-helpers",JAVA,"-cp",BT/"lib/d8.jar","com.android.tools.r8.D8","--min-api","21",
        "--lib",ANDROID,"--classpath",stub_classes,"--output",helper_dex,helper_jar)
    helper_types=run(work,"verify-helper-classes",JAVA,"-cp",cp,"DexBridgeTool","classes",helper_dex/"classes.dex")
    assert all(line.startswith("Lcom/navhud/trafficpilot/") for line in helper_types.splitlines() if line), "Stub classes leaked into added DEX"
    replacements={"AndroidManifest.xml":(work/"AndroidManifest.xml").read_bytes(),
                  "classes.dex":(work/"classes.dex").read_bytes()}
    unsigned=work/"unsigned.apk"
    with zipfile.ZipFile(args.base) as original, zipfile.ZipFile(unsigned,"w") as output:
        for info in original.infolist():
            if not is_signature(info.filename):
                output.writestr(info,replacements.get(info.filename,original.read(info.filename)))
        info=zipfile.ZipInfo("classes2.dex",(1980,1,1,0,0,0)); info.compress_type=zipfile.ZIP_STORED
        output.writestr(info,(helper_dex/"classes.dex").read_bytes())
    aligned=work/"aligned.apk"
    run(work,"zipalign",BT/"zipalign.exe","-P","16","4",unsigned,aligned)
    dist=ROOT/"dist"; dist.mkdir(exist_ok=True)
    signed=dist/f"RedGreenPilot-{BASE_VERSION}-LocalBridge-{BRIDGE_REVISION}.apk"
    run(work,"sign",JAVA,"-jar",BT/"lib/apksigner.jar","sign","--ks",KEYSTORE,
        "--ks-key-alias","androiddebugkey","--ks-pass","pass:android","--key-pass","pass:android",
        "--v1-signing-enabled","true","--v2-signing-enabled","true","--v3-signing-enabled","true",
        "--out",signed,aligned)
    signature=run(work,"independent-signature-verify",JAVA,"-jar",BT/"lib/apksigner.jar","verify","--verbose","--print-certs",signed)
    run(work,"independent-alignment-verify",BT/"zipalign.exe","-c","-P","16","4",signed)
    permissions=run(work,"manifest-permissions",BT/"aapt2.exe","dump","permissions",signed)
    assert "name='"+PERMISSION+"'" in permissions
    assert "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS" in permissions
    manifest_tree=run(work,"manifest-components",BT/"aapt2.exe","dump","xmltree",signed,"--file","AndroidManifest.xml")
    assert BACKGROUND_ACTIVITY in manifest_tree
    badging=run(work,"manifest-badging",BT/"aapt2.exe","dump","badging",signed)
    assert "name='com.mojoxing.light'" in badging and f"versionName='{BASE_VERSION}'" in badging
    mutations=[]; unchanged=[]
    with zipfile.ZipFile(args.base) as original,zipfile.ZipFile(signed) as candidate:
        for name in original.namelist():
            if is_signature(name): continue
            before=sha(original.read(name)); after=sha(candidate.read(name))
            record={"entry":name,"before_sha256":before,"after_sha256":after}
            (mutations if before!=after else unchanged).append(record)
        assert {r["entry"] for r in mutations} == {"AndroidManifest.xml","classes.dex"}
        assert {n for n in candidate.namelist() if n not in original.namelist() and not is_signature(n)} == {"classes2.dex"}
        mutations.append({"entry":"classes2.dex","before_sha256":None,"after_sha256":sha(candidate.read("classes2.dex"))})
        assert sha(candidate.read("classes2.dex")) == sha((helper_dex/"classes.dex").read_bytes())
    cert=re.search(r"Signer #1 certificate SHA-256 digest: ([0-9a-f]+)",signature).group(1)
    report={"candidate":str(signed),"candidate_sha256":sha(signed.read_bytes()),"base_sha256":BASE_SHA,
        "package":"com.mojoxing.light","version_name":BASE_VERSION,"variant":f"LocalBridge-{BRIDGE_REVISION}",
        "signer_certificate_sha256":cert,"work_directory":str(work),"mutations":mutations,
        "unchanged_entry_count":len(unchanged),"unchanged_entries":unchanged,
        "original_class_verification":verification.strip(),"class_normalization":"Sequential labels and explicit default static field values only; no instruction or annotation normalization",
        "added_helper_class_descriptors":helper_types.splitlines(),
        "manifest_change":"Bridge signature permission plus explicit signature-protected BackgroundSettingsActivity; preexisting battery/location permissions preserved",
        "lifecycle_hooks":["l3/a.j(): after original configuration, before normal Boolean return",
                           "l3/a.j(): failure catch invalidates bridge",
                           "l3/a.k(): stop and invalidate before nativeDestroy",
                           "KeepAliveService: observe existing wake acquisition, successful foreground start and destroy",
                           "com/xlsyn/nav/util/c0.s(): preserve native density on portrait/high-DPI phones",
                           "q3/h.c(): keep SDK/service alive on SCREEN_ON without launching background StartActivity popup",
                           "o3/g.t(): keep GPS recovery alive on 20s location_lost without launching background StartActivity popup"],
        "checks":{"aapt2_manifest":True,"original_class_normalized_equivalence":True,
                  "zip_payload_allowlist":True,"independent_signature_verify":True,"independent_zipalign_verify":True},
        "runtime_tested":False,"installed":False,
        "limitations":["Signing certificate changes; vendor SDK may bind signature and reject authorization. Not tested or bypassed.",
            "Background HandlerThread runs while original process and SDK remain alive; this does not bypass Android process killing or deep Doze.",
            "SDK output is read once per second, without creating a second SDK instance or new network client. Actual network behavior remains vendor-owned.",
            "No APK installation, phone permission grant, account operation or service request is performed by this build."]}
    report["background_support"]={"new_service":False,"second_wake_lock":False,"new_permanent_notification":False,
        "existing_notification_id":1001,"existing_notification_channel":"keep_alive_channel",
        "user_confirmation_required":True,"screen_kept_on":False,"background_settings_component":BACKGROUND_ACTIVITY,
        "status_reads":"On page resume/refresh and original service start only; no per-second system polling"}
    (ROOT/f"build-report-{BASE_VERSION}-{BRIDGE_REVISION}.json").write_text(json.dumps(report,ensure_ascii=False,indent=2)+"\n",encoding="utf-8")
    print(json.dumps({k:report[k] for k in ("candidate","candidate_sha256","signer_certificate_sha256","unchanged_entry_count")},ensure_ascii=False),flush=True)


if __name__ == "__main__":
    main()
