#!/usr/bin/env python3
"""Manual APK build for NetWatch (no Gradle daemon required).

Gradle (Android Studio / ./gradlew assembleDebug) is the normal build.
This pipeline exists for environments where the Gradle daemon cannot run
(client<->daemon communication fails in this VM, verified 2026-12-14):
it resolves the Google Mobile Ads dependency graph from Google Maven /
Maven Central POMs, merges library manifests with Google's
manifest-merger, compiles/links all resources with aapt2, compiles Kotlin
with the embeddable compiler, dexes everything with d8 (multidex,
minSdk 26), then zipaligns and debug-signs the APK.

AdMob IDs: Google TEST IDs by default (safe to click, no revenue).
For the real Play release, override with Farok's own NetWatch IDs:
    ADMOB_APP_ID=ca-app-pub-XXXX~YYYY ADMOB_BANNER_ID=ca-app-pub-XXXX/ZZZZ \
    ADMOB_INTERSTITIAL_ID=ca-app-pub-XXXX/WWWW \
        python3 android/scripts/build-manual.py
Output: android/build/outputs/NetWatch-1.0.0-TEST-ads.apk (test IDs)
        android/build/outputs/NetWatch-1.0.0.apk (real IDs)
NEVER click ads in a real-ads build (invalid clicks can suspend AdMob).

Toolchain (override with env): JAVA_HOME/JDK_DIR, ANDROID_SDK_ROOT,
DEPS_CACHE. A debug keystore is taken from DEBUG_KEYSTORE or
~/workspace/.toolchains/debug.keystore, else generated under build/.
"""
import os
import re
import shutil
import subprocess
import sys
import urllib.request
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

HOME = Path.home()
ANDROID_DIR = Path(__file__).resolve().parent.parent
APP_DIR = ANDROID_DIR / "app"
BUILD = ANDROID_DIR / "build" / "manual"
VERSION_CODE, VERSION_NAME = "1", "1.0.0"
MIN_SDK, TARGET_SDK = "26", "36"
PACKAGE = "com.yazid882.netwatch"

ADMOB_APP_ID = os.environ.get(
    "ADMOB_APP_ID", "ca-app-pub-3940256099942544~3347511713")
ADMOB_BANNER_ID = os.environ.get(
    "ADMOB_BANNER_ID", "ca-app-pub-3940256099942544/6300978111")
ADMOB_INTERSTITIAL_ID = os.environ.get(
    "ADMOB_INTERSTITIAL_ID", "ca-app-pub-3940256099942544/1033173712")
ADS_TEST = ADMOB_APP_ID.startswith("ca-app-pub-3940256099942544")
OUT_APK = ANDROID_DIR / "build" / "outputs" / (
    f"NetWatch-{VERSION_NAME}-TEST-ads.apk" if ADS_TEST
    else f"NetWatch-{VERSION_NAME}.apk")

TC = HOME / "workspace/.toolchains"
JDK = Path(os.environ.get("JDK_DIR") or os.environ.get("JAVA_HOME") or TC / "jdk")
SDK = Path(os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
           or TC / "android-sdk")
CACHE = Path(os.environ.get("DEPS_CACHE") or TC / "deps-cache")
ANDROID_JAR = SDK / f"platforms/android-{TARGET_SDK}/android.jar"
BUILD_TOOLS = SDK / f"build-tools/{TARGET_SDK}.0.0"
AAPT2, D8 = BUILD_TOOLS / "aapt2", BUILD_TOOLS / "d8"
ZIPALIGN, APKSIGNER = BUILD_TOOLS / "zipalign", BUILD_TOOLS / "apksigner"

REPOS = ["https://dl.google.com/dl/android/maven2/",
         "https://repo.maven.apache.org/maven2/"]
NS = {"m": "http://maven.apache.org/POM/4.0.0"}

# Root dependencies: app runtime + build tools (kotlin compiler, merger).
APP_ROOTS = [
    ("com.google.android.gms", "play-services-ads", "25.5.0", "aar"),
    ("org.jetbrains.kotlin", "kotlin-stdlib", "2.3.21", "jar"),
]
# Build-tool jars fetched explicitly (resolving their full POM graph pulls
# in all of AGP; these are the jars manifest-merger + kotlinc actually load).
TOOL_JARS = [
    ("org.jetbrains.kotlin", "kotlin-compiler-embeddable", "2.3.21", "jar"),
    ("org.jetbrains.kotlin", "kotlin-stdlib", "2.3.21", "jar"),
    ("org.jetbrains.kotlin", "kotlin-reflect", "2.3.21", "jar"),
    ("org.jetbrains", "annotations", "13.0", "jar"),
    ("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.8.1", "jar"),
    ("org.jetbrains.intellij.deps", "trove4j", "1.0.20200330", "jar"),
    ("com.android.tools.build", "manifest-merger", "31.9.1", "jar"),
    ("com.android.tools", "sdk-common", "31.9.1", "jar"),
    ("com.android.tools", "common", "31.9.1", "jar"),
    ("com.google.guava", "guava", "32.0.1-jre", "jar"),
    ("com.google.guava", "failureaccess", "1.0.2", "jar"),
    ("com.google.guava", "listenablefuture", "9999.0-empty-to-avoid-conflict-with-guava", "jar"),
    ("com.google.code.findbugs", "jsr305", "3.0.2", "jar"),
    ("org.checkerframework", "checker-qual", "3.33.0", "jar"),
    ("com.google.errorprone", "error_prone_annotations", "2.18.0", "jar"),
    ("com.google.j2objc", "j2objc-annotations", "2.8", "jar"),
    ("com.google.code.gson", "gson", "2.10.1", "jar"),
]


def log(*args):
    print("[build-manual]", *args, flush=True)


def run(cmd, **kw):
    log("$", " ".join(str(c) for c in cmd)[:320])
    env = dict(os.environ)
    env["JAVA_HOME"] = str(JDK)
    env["PATH"] = f"{JDK}/bin:" + env.get("PATH", "")
    result = subprocess.run([str(c) for c in cmd], env=env, **kw)
    if result.returncode != 0:
        raise SystemExit(f"command failed ({result.returncode}): {cmd[0]}")
    return result


def fetch(group, artifact, version, ext):
    dest = CACHE / group / artifact / version / f"{artifact}-{version}.{ext}"
    if dest.exists() and dest.stat().st_size > 0:
        return dest
    dest.parent.mkdir(parents=True, exist_ok=True)
    path = f"{group.replace('.', '/')}/{artifact}/{version}/{artifact}-{version}.{ext}"
    for repo in REPOS:
        try:
            req = urllib.request.Request(repo + path,
                                         headers={"User-Agent": "build-manual"})
            with urllib.request.urlopen(req, timeout=180) as resp, \
                    open(dest, "wb") as f:
                shutil.copyfileobj(resp, f)
            if dest.stat().st_size > 0:
                return dest
        except Exception as e:
            log("fetch failed", repo + path, e)
            if dest.exists():
                dest.unlink()
    raise SystemExit(f"could not fetch {group}:{artifact}:{version}.{ext}")


def version_key(v):
    parts = re.split(r"[.\-]", v)
    key = []
    for p in parts:
        if p.isdigit():
            key.append((1, int(p), ""))
        elif p in ("alpha", "beta", "rc", "cr", "snapshot", ""):
            key.append((0, {"alpha": -4, "beta": -3, "rc": -2, "cr": -2,
                            "snapshot": -1, "": 0}[p], ""))
        else:
            m = re.match(r"([a-z]+)(\d*)", p)
            key.append((0, -1, p))
    return key


def clean_version(v):
    v = v.strip()
    if v.startswith("[") and v.endswith("]"):
        v = v[1:-1].split(",")[0]
    return v


def parse_pom(group, artifact, version):
    """Return (properties, [(g,a,v,type,exclusions), ...]) for compile/runtime deps."""
    pom = fetch(group, artifact, version, "pom")
    root = ET.parse(pom).getroot()
    props = {}
    props_el = root.find("m:properties", NS)
    if props_el is not None:
        for child in props_el:
            props[child.tag.split("}")[-1]] = child.text or ""
    props.setdefault("project.version", version)
    props.setdefault("pom.version", version)

    def subst(text):
        if not text:
            return text
        for _ in range(5):
            m = re.search(r"\$\{([^}]+)\}", text)
            if not m or m.group(1) not in props:
                break
            text = text.replace(m.group(0), props[m.group(1)])
        return text

    # dependencyManagement versions (for deps without explicit version)
    managed = {}
    dm = root.find("m:dependencyManagement/m:dependencies", NS)
    if dm is not None:
        for d in dm.findall("m:dependency", NS):
            g = subst(d.findtext("m:groupId", namespaces=NS))
            a = subst(d.findtext("m:artifactId", namespaces=NS))
            v = subst(d.findtext("m:version", namespaces=NS))
            if g and a and v:
                managed[(g, a)] = clean_version(v)

    deps = []
    deps_el = root.find("m:dependencies", NS)
    if deps_el is None:
        return deps
    for d in deps_el.findall("m:dependency", NS):
        scope = d.findtext("m:scope", default="compile", namespaces=NS)
        if scope not in ("compile", "runtime"):
            continue
        if d.findtext("m:optional", default="false", namespaces=NS) == "true":
            continue
        g = subst(d.findtext("m:groupId", namespaces=NS))
        a = subst(d.findtext("m:artifactId", namespaces=NS))
        v = subst(d.findtext("m:version", namespaces=NS))
        if not v:
            v = managed.get((g, a))
        if not (g and a and v) or "${" in v:
            log(f"skip unresolved dep {g}:{a}:{v} from {artifact}")
            continue
        typ = d.findtext("m:type", default="jar", namespaces=NS)
        if typ == "bundle":
            typ = "aar"
        if typ not in ("jar", "aar"):
            continue
        exclusions = set()
        ex_el = d.find("m:exclusions", NS)
        if ex_el is not None:
            for ex in ex_el.findall("m:exclusion", NS):
                exclusions.add((ex.findtext("m:groupId", namespaces=NS),
                                ex.findtext("m:artifactId", namespaces=NS)))
        deps.append((g, a, clean_version(v), typ, exclusions))
    return deps


def resolve(roots):
    """Gradle-like resolution: highest version wins. Returns dict
    (group,artifact) -> (version, type)."""
    selected = {}
    queue = [(g, a, v, t, set()) for g, a, v, t in roots]
    visited = set()
    while queue:
        g, a, v, t, exclusions = queue.pop(0)
        cur = selected.get((g, a))
        if cur and version_key(cur[0]) >= version_key(v):
            continue
        selected[(g, a)] = (v, t)
        if (g, a, v) in visited:
            continue
        visited.add((g, a, v))
        for dg, da, dv, dt, dex in parse_pom(g, a, v):
            if (dg, da) in exclusions:
                continue
            queue.append((dg, da, dv, dt, exclusions | dex))
    return selected


def main():
    for tool in (JDK / "bin/java", ANDROID_JAR, AAPT2, D8, ZIPALIGN, APKSIGNER):
        if not Path(tool).exists():
            raise SystemExit(f"missing toolchain piece: {tool}")
    run(["bash", ANDROID_DIR / "scripts/sync-assets.sh"])
    if BUILD.exists():
        shutil.rmtree(BUILD)
    BUILD.mkdir(parents=True)

    log("resolving app dependencies...")
    app_deps = resolve(APP_ROOTS)
    for (g, a), (v, t) in sorted(app_deps.items()):
        log(f"  dep {g}:{a}:{v} ({t})")

    # Extract AARs; collect jars, res dirs, manifests, assets, native libs.
    aar_root = BUILD / "aars"
    lib_jars, res_dirs, lib_manifests, lib_packages = [], [], [], []
    merged_assets = BUILD / "assets-merged"
    shutil.copytree(APP_DIR / "src/main/assets", merged_assets)
    native_root = BUILD / "native"
    for (g, a), (v, t) in sorted(app_deps.items()):
        try:
            artifact_file = fetch(g, a, v, t)
        except SystemExit:
            # Some POMs omit <type>aar</type> (e.g. androidx.work); retry
            # with the other packaging.
            t = "aar" if t == "jar" else "jar"
            artifact_file = fetch(g, a, v, t)
            log(f"  note {g}:{a}:{v} fetched as {t}")
        if t == "jar":
            lib_jars.append(artifact_file)
            continue
        dest = aar_root / f"{a}-{v}"
        dest.mkdir(parents=True)
        with zipfile.ZipFile(artifact_file) as z:
            z.extractall(dest)
        if (dest / "classes.jar").exists():
            lib_jars.append(dest / "classes.jar")
        for extra in sorted((dest / "libs").glob("*.jar")) if (dest / "libs").exists() else []:
            lib_jars.append(extra)
        if (dest / "res").exists() and any((dest / "res").rglob("*")):
            res_dirs.append(dest / "res")
        manifest = dest / "AndroidManifest.xml"
        if manifest.exists():
            lib_manifests.append(manifest)
            m = re.search(r'package="([^"]+)"', manifest.read_text(errors="ignore"))
            if m and m.group(1) != PACKAGE:
                lib_packages.append(m.group(1))
        if (dest / "assets").exists():
            for f in (dest / "assets").rglob("*"):
                if f.is_file():
                    target = merged_assets / f.relative_to(dest / "assets")
                    target.parent.mkdir(parents=True, exist_ok=True)
                    if not target.exists():
                        shutil.copy(f, target)
        if (dest / "jni").exists():
            for so in (dest / "jni").rglob("*.so"):
                target = native_root / so.relative_to(dest / "jni")
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy(so, target)

    # Manifest merge with Google's manifest-merger.
    tool_jars = [str(fetch(g, a, v, t)) for g, a, v, t in TOOL_JARS]
    main_manifest = BUILD / "main-AndroidManifest.xml"
    text = (APP_DIR / "src/main/AndroidManifest.xml").read_text()
    text = text.replace("<manifest ", f'<manifest package="{PACKAGE}" ', 1)
    text = text.replace("${admobAppId}", ADMOB_APP_ID)
    # Manifest merger needs uses-sdk in the main manifest to validate
    # library minSdk requirements (Gradle injects it from defaultConfig).
    text = text.replace(
        "</manifest>",
        f'    <uses-sdk android:minSdkVersion="{MIN_SDK}" '
        f'android:targetSdkVersion="{TARGET_SDK}" />\n</manifest>')
    main_manifest.write_text(text)
    merged_manifest = BUILD / "merged-AndroidManifest.xml"
    merger_cmd = [JDK / "bin/java", "-cp", ":".join(tool_jars),
                  "com.android.manifmerger.Merger",
                  "--main", main_manifest,
                  "--out", merged_manifest,
                  "--log", "WARNING"]
    # Library manifests use ${applicationId} placeholders (e.g. provider
    # authorities); the merger CLI has no placeholder substitution, so
    # substitute in copies before merging.
    for i, lm in enumerate(lib_manifests):
        text = lm.read_text(errors="ignore")
        if "${applicationId}" in text:
            copy = BUILD / f"lib-manifest-{i}.xml"
            copy.write_text(text.replace("${applicationId}", PACKAGE))
            lm = copy
        merger_cmd += ["--libs", lm]
    run(merger_cmd)
    log("merged manifest:", merged_manifest.stat().st_size, "bytes")

    # Foreground-only guarantee: the AdMob dependency graph merges in
    # WorkManager/Room components (SystemForegroundService, boot
    # RescheduleReceiver, ...) and FOREGROUND_SERVICE /
    # RECEIVE_BOOT_COMPLETED / WAKE_LOCK permissions. The app manifest
    # marks them tools:node="remove" (honoured by Gradle/AGP), but this
    # manifest-merger CLI keeps the stubs, so strip them explicitly here.
    # NetWatch never schedules background work; the only service left is
    # the AdMob SDK's own AdService (not a foreground service).
    strip_permissions = {
        "android.permission.FOREGROUND_SERVICE",
        "android.permission.RECEIVE_BOOT_COMPLETED",
        "android.permission.WAKE_LOCK",
    }
    strip_components = {
        "androidx.work.impl.foreground.SystemForegroundService",
        "androidx.work.impl.background.systemalarm.SystemAlarmService",
        "androidx.work.impl.background.systemjob.SystemJobService",
        "androidx.room.MultiInstanceInvalidationService",
        "androidx.work.impl.background.systemalarm.RescheduleReceiver",
        "androidx.work.impl.background.systemalarm.ConstraintProxyUpdateReceiver",
        "androidx.work.impl.utils.ForceStopRunnable$BroadcastReceiver",
        "androidx.work.impl.diagnostics.DiagnosticsReceiver",
        "androidx.work.impl.background.systemalarm.ConstraintProxy$BatteryChargingProxy",
        "androidx.work.impl.background.systemalarm.ConstraintProxy$BatteryNotLowProxy",
        "androidx.work.impl.background.systemalarm.ConstraintProxy$StorageNotLowProxy",
        "androidx.work.impl.background.systemalarm.ConstraintProxy$NetworkStateProxy",
    }
    ET.register_namespace("android", "http://schemas.android.com/apk/res/android")
    ET.register_namespace("tools", "http://schemas.android.com/tools")
    android_ns = "{http://schemas.android.com/apk/res/android}"
    tools_ns = "{http://schemas.android.com/tools}"
    tree = ET.parse(merged_manifest)
    root = tree.getroot()
    removed = []
    for el in list(root):
        if el.tag == "uses-permission" and (
                el.get(android_ns + "name") in strip_permissions
                or el.get(tools_ns + "node") == "remove"):
            root.remove(el)
            removed.append(el.get(android_ns + "name"))
    app_el = root.find("application")
    if app_el is not None:
        for el in list(app_el):
            if el.tag in ("service", "receiver") and (
                    el.get(android_ns + "name") in strip_components
                    or el.get(tools_ns + "node") == "remove"):
                app_el.remove(el)
                removed.append(el.get(android_ns + "name"))
    tree.write(merged_manifest, encoding="utf-8", xml_declaration=True)
    log("stripped background components/permissions:", removed)

    # Compile + link resources (app first, then libraries as overlays).
    flats = []
    app_flat = BUILD / "res-app.zip"
    run([AAPT2, "compile", "--dir", APP_DIR / "src/main/res", "-o", app_flat])
    flats.append(app_flat)
    for i, rd in enumerate(res_dirs):
        flat = BUILD / f"res-lib{i}.zip"
        run([AAPT2, "compile", "--dir", rd, "-o", flat])
        flats.append(flat)
    (BUILD / "res-flats.txt").write_text("\n".join(str(f) for f in flats))
    gen_dir = BUILD / "gen"
    gen_dir.mkdir()
    unsigned = BUILD / "unsigned.apk"
    link_cmd = [AAPT2, "link", "-o", unsigned, "-I", ANDROID_JAR,
                "--manifest", merged_manifest, "-A", merged_assets,
                "--java", gen_dir,
                "--min-sdk-version", MIN_SDK,
                "--target-sdk-version", TARGET_SDK,
                "--version-code", VERSION_CODE,
                "--version-name", VERSION_NAME,
                "--auto-add-overlay"]
    if lib_packages:
        link_cmd += ["--extra-packages", ":".join(sorted(set(lib_packages)))]
    run(link_cmd + flats)

    # Generated R classes + BuildConfig.
    buildconfig_dir = gen_dir / "com/yazid882/netwatch"
    buildconfig_dir.mkdir(parents=True, exist_ok=True)
    (buildconfig_dir / "BuildConfig.java").write_text(f"""package {PACKAGE};
public final class BuildConfig {{
    public static final boolean DEBUG = true;
    public static final String APPLICATION_ID = "{PACKAGE}";
    public static final String BUILD_TYPE = "debug";
    public static final int VERSION_CODE = {VERSION_CODE};
    public static final String VERSION_NAME = "{VERSION_NAME}";
    public static final String ADMOB_APP_ID = "{ADMOB_APP_ID}";
    public static final String ADMOB_BANNER_ID = "{ADMOB_BANNER_ID}";
    public static final String ADMOB_INTERSTITIAL_ID = "{ADMOB_INTERSTITIAL_ID}";
    public static final boolean ADS_TEST = {str(ADS_TEST).lower()};
}}
""")
    r_classes = BUILD / "r-classes"
    r_classes.mkdir()
    java_sources = [str(p) for p in gen_dir.rglob("*.java")]
    run([JDK / "bin/javac", "-cp", ANDROID_JAR, "-d", r_classes] + java_sources)

    # Compile Kotlin app sources.
    kotlin_out = BUILD / "kotlin-classes"
    kotlin_out.mkdir()
    sources = [str(p) for p in (APP_DIR / "src/main/java").rglob("*.kt")]
    compiler_jars = [str(fetch(g, a, v, t)) for g, a, v, t in TOOL_JARS
                     if a.startswith("kotlin-compiler") or a in
                     ("kotlin-stdlib", "kotlin-reflect", "annotations",
                      "kotlinx-coroutines-core-jvm", "trove4j")]
    stdlib = fetch("org.jetbrains.kotlin", "kotlin-stdlib", "2.3.21", "jar")
    classpath = ":".join([str(ANDROID_JAR), str(r_classes)] +
                         [str(j) for j in lib_jars])
    run([JDK / "bin/java", "-Xmx1536m", "-cp", ":".join(compiler_jars),
         "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
         "-classpath", classpath, "-d", kotlin_out,
         "-jvm-target", "17", "-no-stdlib", "-no-reflect",
         "-module-name", "netwatch"] + sources)

    # Dex: app + all library jars, duplicate classes removed (first wins,
    # app classes first), multidex via d8 --min-api 26.
    app_jar = BUILD / "app-classes.jar"
    with zipfile.ZipFile(app_jar, "w", zipfile.ZIP_DEFLATED) as jar:
        for base in (kotlin_out, r_classes):
            for f in base.rglob("*"):
                if f.is_file():
                    jar.write(f, str(f.relative_to(base)))
    dex_input_dir = BUILD / "dex-input"
    dex_input_dir.mkdir()
    seen_classes = set()
    dex_inputs = []
    for idx, jar_path in enumerate([app_jar] + lib_jars):
        filtered = dex_input_dir / f"input{idx}.jar"
        kept = 0
        with zipfile.ZipFile(jar_path) as src, \
                zipfile.ZipFile(filtered, "w", zipfile.ZIP_DEFLATED) as dst:
            for name in src.namelist():
                if not name.endswith(".class") or name in seen_classes:
                    continue
                if name.startswith("META-INF/") or name == "module-info.class":
                    continue
                seen_classes.add(name)
                dst.writestr(name, src.read(name))
                kept += 1
        if kept:
            dex_inputs.append(filtered)
    log(f"dex inputs: {len(dex_inputs)} jars, {len(seen_classes)} classes")
    dex_dir = BUILD / "dex"
    dex_dir.mkdir()
    env = dict(os.environ, JAVA_HOME=str(JDK), _JAVA_OPTIONS="-Xmx2048m")
    env["PATH"] = f"{JDK}/bin:" + env.get("PATH", "")
    log("$ d8 (multidex) ...")
    result = subprocess.run(
        [str(D8), "--min-api", MIN_SDK, "--lib", str(ANDROID_JAR),
         "--output", str(dex_dir)] + [str(j) for j in dex_inputs], env=env)
    if result.returncode != 0:
        raise SystemExit("d8 failed")
    dex_files = sorted(dex_dir.glob("classes*.dex"))
    log("dex files:", [(d.name, d.stat().st_size) for d in dex_files])

    # Package dex + native libs, zipalign, debug-sign.
    packaged = BUILD / "packaged.apk"
    shutil.copy(unsigned, packaged)
    with zipfile.ZipFile(packaged, "a") as apk:
        existing = set(apk.namelist())
        for dex in dex_files:
            if dex.name not in existing:
                apk.write(dex, dex.name, compress_type=zipfile.ZIP_DEFLATED)
        if native_root.exists():
            for so in sorted(native_root.rglob("*.so")):
                arc = "lib/" + str(so.relative_to(native_root))
                if arc not in existing:
                    # Stored uncompressed for direct mmap; zipalign -p
                    # page-aligns them.
                    apk.write(so, arc, compress_type=zipfile.ZIP_STORED)
    aligned = BUILD / "aligned.apk"
    run([ZIPALIGN, "-p", "-f", "4", packaged, aligned])

    keystore = Path(os.environ.get("DEBUG_KEYSTORE") or TC / "debug.keystore")
    if not keystore.exists():
        keystore = BUILD / "debug.keystore"
        run([JDK / "bin/keytool", "-genkeypair", "-v", "-keystore", keystore,
             "-storepass", "android", "-keypass", "android",
             "-alias", "androiddebugkey", "-keyalg", "RSA", "-keysize", "2048",
             "-validity", "10000", "-dname", "CN=Android Debug,O=Android,C=US"])
    OUT_APK.parent.mkdir(parents=True, exist_ok=True)
    run([APKSIGNER, "sign", "--ks", keystore, "--ks-pass", "pass:android",
         "--key-pass", "pass:android", "--out", OUT_APK, aligned])
    run([APKSIGNER, "verify", "--verbose", OUT_APK])
    run([AAPT2, "dump", "badging", OUT_APK])
    log(f"APK built ({'TEST ads' if ADS_TEST else 'REAL ads'}): "
        f"{OUT_APK} ({OUT_APK.stat().st_size} bytes)")


if __name__ == "__main__":
    main()
