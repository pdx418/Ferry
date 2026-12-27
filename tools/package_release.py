"""Package the two verified builds. Never sign, install, publish, or use a running data directory."""
import argparse
from hashlib import sha256
import io
import os
from pathlib import Path
import re
import subprocess
import zipfile

from build_windows import check_paths
from release_notices import collect, DESKTOP, RELEASE, ROOT, require

APP = ROOT / "android/app"
APK = APP / "build/outputs/apk/release/app-release.apk"
OUT = ROOT / "dist"
LEGAL = ("LICENSE", "NOTICE", "BRANDING.md", "THIRD_PARTY_NOTICES.md")
PAGES = ("download.html", "error-403.html", "upload.html")


def version():
    win = re.search(r"^version: (\d+\.\d+\.\d+)\+\d+\s*$",
                    (DESKTOP / "app/pubspec.yaml").read_text("utf-8"), re.M)
    require(win and f'versionName = "{win[1]}"' in (APP / "build.gradle.kts").read_text("utf-8"),
            "Android and Windows versions differ")
    return win[1]


def command(*args):
    return subprocess.check_output([str(arg) for arg in args], encoding="utf-8", errors="replace")


def android(release, cert):
    tools = Path(os.environ["ANDROID_HOME"]) / "build-tools/36.0.0"
    java = Path(os.environ["JAVA_HOME"]) / "bin/java.exe"
    signer = tools / "lib/apksigner.jar"
    signed = command(java, "-jar", signer, "verify", "--print-certs", APK)
    digests = re.findall(r"Signer #\d+ certificate SHA-256 digest: ([\da-fA-F]{64})", signed)
    require([s.lower() for s in digests] == [cert.lower()], "Unexpected signing certificate")
    badging = command(tools / "aapt2.exe", "dump", "badging", APK)
    require("package: name='com.lsdlite.ferry'" in badging and f"versionName='{release}'" in badging and
            "application-debuggable" not in badging, "Expected the signed, non-debuggable official APK")
    for level in ["COARSE", "FINE"]:
        require(f"ACCESS_{level}_LOCATION' maxSdkVersion='32'" in badging, "Unexpected location scope")
    manifest = command(tools / "aapt2.exe", "dump", "xmltree", "--file", "AndroidManifest.xml", APK)
    require(re.search(r":allowBackup\([^)]+\)=false", manifest) and ":dataExtractionRules(" in manifest
            and ":fullBackupContent(" in manifest, "Missing backup exclusions")
    for provider in ["qqdrag", "fileprovider"]:
        require(f'"com.lsdlite.ferry.{provider}"' in manifest, "Unexpected provider authority")
    with zipfile.ZipFile(APK) as archive:
        require(archive.testzip() is None, "APK integrity failure")
        for name in archive.namelist():
            require(not re.search(r"(?i)\.(?:p12|pfx|pem|jks|keystore|key|dpapi)$", name), "Private material in APK")
        for name in (*LEGAL, "licenses/android.tsv"):
            path = ROOT / name
            require(archive.read("assets/ferry-licenses/" + path.name) == path.read_bytes(),
                    f"Missing or stale APK notice: {name}")
    print(f"Android certificate SHA-256 {digests[0]}")
    return APK.read_bytes()


def release_assets():
    expected = set((ROOT / "tools/windows-files.txt").read_text("utf-8").splitlines())
    files = {p.relative_to(RELEASE).as_posix(): p for p in RELEASE.rglob("*") if p.is_file()}
    require(files.keys() == expected,
            f"Review portable directory. Extra {files.keys() - expected}, missing {expected - files.keys()}")
    check_paths(RELEASE)
    result = {}
    for key, path in files.items():
        require(path.resolve() == RELEASE.resolve() / key and path.stat().st_size, f"Invalid build artifact {key}")
        result[key] = path.read_bytes()
    for page in PAGES:
        result["web/" + page] = (DESKTOP / "packages/core/assets/web" / page).read_bytes()
    for name in LEGAL:
        result[name] = (ROOT / name).read_bytes()
    for path in sorted((ROOT / "licenses").glob("*.tsv")):
        require(path.name in ("android.tsv", "rust-windows.tsv", "dart.tsv", "cargokit-build.tsv"),
                "Unexpected inventory")
        result["licenses/" + path.name] = path.read_bytes()
    for file, text in collect().items():
        result["licenses/" + file] = text.encode("utf-8")
    return result


def windows(release):
    payload = release_assets()
    prefix = f"Ferry-{release}/"
    result = io.BytesIO()
    with zipfile.ZipFile(result, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        for path, content in sorted(payload.items()):
            archive.writestr(prefix + path, content)
    with zipfile.ZipFile(result) as archive:
        require(len(archive.namelist()) == len(payload), "Unexpected ZIP contents")
        for path, content in payload.items():
            require(archive.read(prefix + path) == content, f"Corrupted ZIP entry: {path}")
    print(f"Verified {len(payload)} files in the portable archive.")
    return result.getvalue()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--certificate-sha256", required=True,
                        help="Public SHA-256 digest of the expected signing certificate, in hex without colons.")
    args = parser.parse_args()
    require(re.fullmatch("[a-fA-F0-9]{64}", args.certificate_sha256), "Invalid public certificate digest")
    release = version()
    binary = {
        f"Ferry-{release}-Android.apk": android(release, args.certificate_sha256),
        f"Ferry-{release}-Windows-x64.zip": windows(release),
    }
    require(not OUT.is_symlink() and OUT.resolve() == ROOT / "dist", "Output directory is redirected")
    OUT.mkdir(exist_ok=True)
    binary["SHA256SUMS.txt"] = "".join(f"{sha256(data).hexdigest()}  {key}\n"
                                      for key, data in binary.items()).encode("utf-8")
    require(not any((OUT / name).exists() for name in binary), "Archive exists. Use a fresh checkout.")
    for key, data in binary.items():
        with (OUT / key).open("xb") as output:
            output.write(data)
        require(sha256((OUT / key).read_bytes()).digest() == sha256(data).digest(), f"Copy error: {key}")
        print("Ready:", key)


if __name__ == "__main__":
    main()
