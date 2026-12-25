"""Offline verifier for this repository's local development builds."""

from __future__ import annotations

import argparse
import hashlib
import os
import re
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
import zipfile
from collections import Counter
from datetime import datetime
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def resolve_sdk() -> Path:
    """Find the Android SDK from the environment or the ignored local.properties."""
    sdk = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
    local = ROOT / "local.properties"
    if not sdk and local.is_file():
        for line in local.read_text(encoding="utf-8").splitlines():
            if line.startswith("sdk.dir="):
                sdk = line.split("=", 1)[1].strip().replace("\\:", ":").replace("\\\\", "\\")
                break
    if not sdk:
        raise RuntimeError("Android SDK not found; set ANDROID_SDK_ROOT or sdk.dir in local.properties")
    return Path(sdk) / "build-tools" / "37.0.0"


SDK = resolve_sdk()
EXCLUDED_ENTRY = re.compile(
    r"(?i)(?:^|/)(?:reference|screenshots?|decompiled|jadx(?:_out)?|apktool(?:_out)?|"
    r"pc-extract|local_dev_token|credentials?|\.env)(?:/|\.|$)|"
    r"\.(?:apk|aab|md|css|js|jks|keystore|pem|smali|kt|java)$"
)
ANDROID = "{http://schemas.android.com/apk/res/android}"


def run(*args: object, expected: int = 0) -> str:
    result = subprocess.run([str(item) for item in args], capture_output=True, cwd=ROOT)
    output = (result.stdout + result.stderr).decode("utf-8", errors="replace")
    if result.returncode != expected:
        raise RuntimeError(f"{args[0]} returned {result.returncode}:\n{output[-3500:]}")
    return output


def has_release_signing() -> bool:
    return (ROOT / "keystore.properties").is_file() or bool(os.environ.get("WTA_KEYSTORE_FILE", "").strip())


def build(stamp: str, local_release: bool, release_version: str | None, unsigned_release: bool, build_seq: int) -> Path:
    if not re.fullmatch(r"[0-9]{8}-[0-9]{6}", stamp):
        raise ValueError("Build stamp must be yyyyMMdd-HHmmss")
    args: list[object] = [
        ROOT / "gradlew.bat",
        "testDebugUnitTest",
        "lintDebug",
        "assembleDebug",
        "assembleRelease",
        f"-PwtaBuildStamp={stamp}",
        f"-PwtaBuildSeq={build_seq}",
    ]
    if local_release:
        args.append("-PwtaLocalRelease=true")
    if unsigned_release:
        args.append("-PwtaUnsignedRelease=true")
    if release_version:
        args.append(f"-PwtaReleaseVersion={release_version}")
    args.extend(("--offline", "--console=plain"))
    log = run(*args)
    report = ROOT / "build" / f"verify-local-{stamp}.log"
    report.parent.mkdir(parents=True, exist_ok=True)
    report.write_text(log, encoding="utf-8", newline="\n")
    print(f"Gradle log: {report.relative_to(ROOT)}")
    assert_test_results()
    return report


def assert_test_results() -> None:
    report = ROOT / "app/build/reports/tests/testDebugUnitTest/index.html"
    html = report.read_text(encoding="utf-8")
    suites = sorted(set(re.findall(r'href="(cn\.ogay\.wta\.[^"/]+)/index\.html', html)))
    if not suites:
        raise AssertionError("Gradle test suite index is missing")
    counts: Counter[str] = Counter()
    case_names: set[tuple[str, str]] = set()
    all_names: list[tuple[str, str]] = []
    for name in suites:
        path = ROOT / "app/build/test-results/testDebugUnitTest" / f"TEST-{name}.xml"
        suite = ET.parse(path).getroot()
        if suite.get("name") != name:
            raise AssertionError(f"unexpected test suite name: {path}")
        cases = suite.findall("testcase")
        if len(cases) != int(suite.get("tests", "-1")):
            raise AssertionError(f"test report count does not match XML: {path}")
        for field in ("tests", "failures", "errors", "skipped"):
            counts[field] += int(suite.get(field, "0"))
        for case in cases:
            all_names.append((case.get("classname", ""), case.get("name", "")))
            if any(case.find(tag) is not None for tag in ("failure", "error", "skipped")):
                raise AssertionError(f"test did not pass: {name}.{case.get('name')}")
    case_names.update(all_names)
    if len(case_names) != len(all_names) or counts["tests"] != len(case_names):
        raise AssertionError("test cases are duplicated or counts differ")
    if any(counts[key] for key in ("failures", "errors", "skipped")):
        raise AssertionError(f"test suite is not fully green: {dict(counts)}")
    required = {
        "parsesDataEnvelope",
        "rateLimitRetriesWithRateLimitBackoffThenSucceeds",
        "filterKeepsUniversalAndTargetRoleOnly",
        "updateUsesPutAndDecodesReturnedProfile",
        "parsesEngineAndSocketFrames",
        "snapshotKeepsAppearanceDeliveredBeforeMembership",
        "unchangedPositionsReuseThePackedGrid",
    }
    found = {name for _, name in case_names}
    missing = required - found
    if missing:
        raise AssertionError(f"required JVM regression cases are missing: {sorted(missing)}")
    print(f"JVM: {len(suites)} suites, {counts['tests']} unique tests; no failures, errors or skips")
    lint_results()


def lint_results() -> None:
    path = ROOT / "app/build/reports/lint-results-debug.xml"
    document = ET.parse(path).getroot()
    issues = document.findall("issue")
    totals = Counter(issue.get("severity") for issue in issues)
    if totals["Error"] or totals["Fatal"]:
        raise AssertionError(f"lint errors: {dict(totals)}")
    print(f"Lint: {totals['Error']} errors, {totals['Warning']} warnings (fatal=0)")


def expected_version(stamp: str, release_version: str | None, build_seq: int) -> tuple[str, int]:
    local = datetime.strptime(stamp, "%Y%m%d-%H%M%S")
    version = release_version if release_version else "0.2.0-test." + stamp
    code = ((local.year % 100) * 10_000 + local.month * 100 + local.day) * 100 + build_seq
    return version, code


def verify_package(kind: str, stamp: str, local_release: bool, signed_release: bool, release_version: str | None, build_seq: int) -> tuple[Path, str]:
    version, code = expected_version(stamp, release_version, build_seq)
    label = "release-local" if local_release and kind == "release" else kind
    directory = ROOT / "app/build/outputs/apk" / kind
    metadata = json_read(directory / "output-metadata.json")
    if metadata.get("applicationId") != ("cn.ogay.wta.localrelease" if local_release and kind == "release" else "cn.ogay.wta"):
        raise AssertionError(f"wrong application id: {metadata.get('applicationId')}")
    if metadata.get("variantName") != kind or len(metadata.get("elements", [])) != 1:
        raise AssertionError("expected a single Android APK output")
    element = metadata["elements"][0]
    apk = directory / element["outputFile"]
    if not apk.is_file() or apk.name != f"WuwaTappoAndroid-{label}-{version}.apk":
        raise AssertionError(f"APK is missing or mislabeled: {apk}")
    if element["versionName"] != version or element["versionCode"] != code:
        raise AssertionError("Android APK version metadata does not match the build stamp")
    digest = hashlib.sha256(apk.read_bytes()).hexdigest().upper()
    verify_alignment(apk)
    verify_archive(apk)
    verify_badging(apk, kind, version, code, local_release)
    verify_signer(apk, kind, local_release, signed_release)
    print(f"{kind}: {apk.relative_to(ROOT)} ({apk.stat().st_size} bytes)")
    print(f"  versionCode={code}; SHA-256={digest}")
    return apk, digest


def json_read(path: Path) -> dict:
    import json

    return json.loads(path.read_text(encoding="utf-8"))


def verify_alignment(apk: Path) -> None:
    run(SDK / "zipalign.exe", "-c", "4", apk)


def verify_archive(apk: Path) -> None:
    with zipfile.ZipFile(apk) as archive:
        names = archive.namelist()
        if archive.testzip() is not None:
            raise AssertionError(f"ZIP CRC failure: {apk}")
        if len(names) != len(set(names)):
            raise AssertionError(f"duplicate archive paths: {apk}")
        excluded = [name for name in names if EXCLUDED_ENTRY.search(name)]
        if excluded:
            raise AssertionError(f"excluded entries found in {apk}: {excluded}")
        for file_name in ("assets/licenses/Shizuku-API.txt", "assets/licenses/libsu.txt"):
            source = ROOT / "app/src/main" / file_name
            if archive.read(file_name) != source.read_bytes():
                raise AssertionError(f"bundled license differs from source: {file_name}")
        print(f"  ZIP CRC/paths: {len(names)} entries; two bundled license texts match source")


def verify_badging(apk: Path, kind: str, version: str, code: int, local_release: bool) -> None:
    output = run(SDK / "aapt2.exe", "dump", "badging", apk)
    app_id = "cn.ogay.wta.localrelease" if local_release and kind == "release" else "cn.ogay.wta"
    checks = (
        f"package: name='{app_id}'",
        f"versionCode='{code}'",
        f"versionName='{version}'",
        "minSdkVersion:'31'",
        "targetSdkVersion:'37'",
        "launchable-activity: name='cn.ogay.wta.feature.login.LoginActivity'",
    )
    for value in checks:
        if value not in output:
            raise AssertionError(f"aapt2 badging check failed for {apk}: {value}")
    tree = run(SDK / "aapt2.exe", "dump", "xmltree", apk, "--file", "AndroidManifest.xml")
    for name in (
        "cn.ogay.wta.app.MainActivity",
        "cn.ogay.wta.overlay.PetOverlayBootReceiver",
        "android.intent.action.BOOT_COMPLETED",
        "android.intent.action.MY_PACKAGE_REPLACED",
        "android.permission.SYSTEM_ALERT_WINDOW",
        "rikka.shizuku.ShizukuProvider",
        "android.permission.INTERACT_ACROSS_USERS_FULL",
    ):
        if name not in tree:
            raise AssertionError(f"manifest item is missing: {name}")
    provider = tree.split("E: provider", 1)[1].split("E: ", 1)[0]
    if "android.permission.INTERACT_ACROSS_USERS_FULL" not in provider:
        raise AssertionError("Shizuku provider protection is missing")
    forbidden = ("E: service ", "android.permission.FOREGROUND_SERVICE", "POST_NOTIFICATIONS", "BIND_ACCESSIBILITY_SERVICE", "INJECT_EVENTS")
    if any(value in tree for value in forbidden):
        raise AssertionError(f"unexpected service or permission appears in {apk}")
    print(f"  Manifest: {app_id}; SDK 31/37; LoginActivity; protected ShizukuProvider; no services or prohibited input permissions")


def verify_signer(apk: Path, kind: str, local_release: bool, signed_release: bool) -> None:
    must_be_signed = kind == "debug" or (kind == "release" and (local_release or signed_release))
    result = subprocess.run([str(SDK / "apksigner.bat"), "verify", "--verbose", str(apk)], capture_output=True)
    output = (result.stdout + result.stderr).decode("utf-8", errors="replace")
    if must_be_signed:
        if result.returncode != 0 or "Verified using v2 scheme (APK Signature Scheme v2): true" not in output:
            raise AssertionError(f"signed APK verification failed: {output}")
        if "Number of signers: 1" not in output:
            raise AssertionError(f"expected one signer: {output}")
        if kind == "debug":
            print("  Signer: v2 valid; exactly one local signer")
        elif local_release:
            print("  Signer: v2 valid; exactly one local debug-key signer")
        else:
            print("  Signer: v2 valid; exactly one release signer")
        if kind == "release":
            mapping = ROOT / "app/build/outputs/mapping/release/mapping.txt"
            rules = mapping.read_text(encoding="utf-8")
            for class_name in ("cn.ogay.wta.input.TouchReader", "cn.ogay.wta.input.RootTouchService"):
                if f"{class_name} -> {class_name}:" not in rules:
                    raise AssertionError(f"R8 removed a name-started authorized reader: {class_name}")
            print("  R8: both name-started input readers retain their required class names")
    elif result.returncode != 1 or "DOES NOT VERIFY" not in output or "Missing META-INF/MANIFEST.MF" not in output:
        raise AssertionError(f"ordinary Release must remain unsigned: {output}")
    else:
        print("  Signer: ordinary Release intentionally unsigned")


def verify_resource_manifest() -> None:
    manifest = ROOT / "tools/ui-assets.sha256"
    entries = [line.split("  ", 1) for line in manifest.read_text(encoding="utf-8").splitlines()]
    if not entries or any(len(entry) != 2 for entry in entries):
        raise AssertionError("UI asset checksum file is empty or malformed")
    if len(entries) != len({path for _, path in entries}):
        raise AssertionError("UI asset checksum file has duplicate paths")
    expected = {path: digest.lower() for digest, path in entries}
    for name, digest in expected.items():
        file = ROOT / name
        if not file.is_file() or file.is_symlink():
            raise AssertionError(f"missing or unsafe UI asset: {name}")
        if hashlib.sha256(file.read_bytes()).hexdigest() != digest:
            raise AssertionError(f"UI asset checksum mismatch: {name}")
    actual = {
        file.relative_to(ROOT).as_posix()
        for directory in (ROOT / "app/src/main/res/drawable-nodpi", ROOT / "app/src/main/res/font")
        for file in directory.iterdir()
        if file.suffix.lower() in {".png", ".ttf"} and file.is_file()
    }
    actual.add("app/src/main/res/drawable/ic_launcher_background.xml")
    for directory in (ROOT / "app/src/main/res/mipmap-hdpi", ROOT / "app/src/main/res/mipmap-mdpi", ROOT / "app/src/main/res/mipmap-xhdpi", ROOT / "app/src/main/res/mipmap-xxhdpi", ROOT / "app/src/main/res/mipmap-xxxhdpi"):
        for file in directory.glob("ic_launcher_foreground.png"):
            actual.add(file.relative_to(ROOT).as_posix())
    if actual != set(expected):
        raise AssertionError(f"UI asset inventory changed: missing={sorted(actual - set(expected))}; stale={sorted(set(expected) - actual)}")
    print(f"UI assets: {len(expected)} checksum-verified files")
    verify_gitignore()


def verify_gitignore() -> None:
    samples = (
        "docs/LOCAL_DEV_TOKEN.md",
        "reference/secret.apk",
        "screenshots/device.png",
        "build/local.apk",
        "local.properties",
        "local.keystore",
        "keystore.properties",
        "wta-release.jks",
        ".env.local",
        "build-check.log",
    )
    tracked_ui = (
        "app/src/main/res/drawable-nodpi/ui_paper.png",
        "app/src/main/res/drawable/ic_launcher_background.xml",
        "app/src/main/res/mipmap-hdpi/ic_launcher_foreground.png",
        "app/src/main/res/font/wuwa_medium.ttf",
    )
    with tempfile.TemporaryDirectory(prefix="wta-gitignore-check-") as temp:
        git_dir = Path(temp) / ".git"
        run("git", "init", "-q", temp)
        base = ["git", f"--git-dir={git_dir}", f"--work-tree={ROOT}", "-c", f"core.excludesFile={os.devnull}", "check-ignore", "--no-index"]
        output = subprocess.run([*base, "-z", "--stdin"], input=("\0".join(samples) + "\0").encode(), capture_output=True)
        found = output.stdout.decode("utf-8").strip("\0").split("\0") if output.stdout else []
        if set(found) != set(samples):
            raise AssertionError(f"private local paths are not all ignored: {sorted(set(samples) - set(found))}")
        visible = subprocess.run([*base, *tracked_ui], capture_output=True)
        if visible.returncode != 1 or visible.stdout.strip():
            raise AssertionError(f"UI resources must stay tracked, not ignored: {visible.stdout.decode('utf-8', errors='replace')}")
    print(f".gitignore: {len(samples)} private/build samples ignored; {len(tracked_ui)} UI samples are not ignored")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--build", action="store_true", help="run full offline JVM, lint, Debug and Release build")
    parser.add_argument("--local-release", action="store_true", help="also sign a separate local-only R8 Release with the Android debug key")
    parser.add_argument("--unsigned-release", action="store_true", help="force an unsigned Release build/check even if release signing is configured")
    parser.add_argument("--release-version", help="formal versionName (e.g. 0.2.0) instead of 0.2.0-test.<stamp>")
    parser.add_argument("--build-seq", type=int, default=1, help="daily sequence number (1..99) for YYMMDDNN versionCode")
    parser.add_argument("--stamp", help="yyyyMMdd-HHmmss common build label; defaults to current local time")
    parser.add_argument("--debug-stamp", help="debug APK label when checking outputs from separate builds")
    parser.add_argument("--release-stamp", help="release APK label when checking outputs from separate builds")
    options = parser.parse_args()
    stamp = options.stamp or datetime.now().astimezone().strftime("%Y%m%d-%H%M%S")
    release_version = options.release_version.strip() if options.release_version else None
    if not 1 <= options.build_seq <= 99:
        parser.error("--build-seq must be between 1 and 99")
    if options.local_release and options.unsigned_release:
        parser.error("--local-release and --unsigned-release cannot be combined")
    if options.local_release and not options.build:
        parser.error("--local-release requires --build")
    if options.build and (options.debug_stamp or options.release_stamp):
        parser.error("separate artifact stamps cannot be combined with --build")
    if options.build:
        build(stamp, options.local_release, release_version, options.unsigned_release, options.build_seq)
    debug_stamp = options.debug_stamp or stamp
    release_stamp = options.release_stamp or stamp
    signed_release = (not options.local_release) and (not options.unsigned_release) and has_release_signing()
    print(f"Local verifier: debug={debug_stamp}, release={release_stamp}")
    verify_package("debug", debug_stamp, False, False, release_version, options.build_seq)
    verify_package("release", release_stamp, options.local_release, signed_release, release_version, options.build_seq)
    verify_resource_manifest()
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (AssertionError, OSError, RuntimeError, ValueError, zipfile.BadZipFile, ET.ParseError) as failure:
        print(f"FAIL: {failure}", file=sys.stderr)
        raise SystemExit(1) from failure
