"""Build the portable Windows app without absolute source paths in the binaries."""
import argparse
from contextlib import contextmanager
import json
import os
from pathlib import Path
import shutil
import subprocess
from release_notices import DESKTOP, RELEASE, ROOT, locked, require


def environment(offline):
    env = os.environ.copy()
    if offline:
        env.update(FERRY_OFFLINE="1", CARGO_NET_OFFLINE="true")
    # Avoid WinRT exception locations and the full linker debug database path.
    env["CL"] = (env.get("CL", "") + " /DWINRT_NO_SOURCE_LOCATION").strip()
    env["LINK"] = (env.get("LINK", "") + " /PDBALTPATH:%_PDB%").strip()
    # Encoded flags keep spaces in installation paths intact.
    flags = env.get("CARGO_ENCODED_RUSTFLAGS", "").split("\x1f")
    if not flags[0]:
        flags = env.get("RUSTFLAGS", "").split()
    for folder, label in build_roots(env):
        for form in dict.fromkeys([str(folder), folder.as_posix()]):
            flags.append("--remap-path-prefix=" + form + "=" + label)
    env["CARGO_ENCODED_RUSTFLAGS"] = "\x1f".join(flags)
    return env


def build_roots(env):
    return [
        (Path.home(), "user"),
        (Path(env.get("CARGO_HOME", Path.home() / ".cargo")).resolve(), "cargo"),
        (Path(env.get("RUSTUP_HOME", Path.home() / ".rustup")).resolve(), "rustup"),
        (ROOT, "ferry"),
    ]


@contextmanager
def registrant_package():
    # Flutter 3.41 emits a file: URI for the generated registrant unless PackageConfig
    # can resolve it to a package: URI. Only adjust this checkout's generated config.
    config = DESKTOP / ".dart_tool/package_config.json"
    original = config.read_bytes()
    data = json.loads(original)
    require(data["configVersion"] == 2 and data["flutterVersion"] == "3.41.9",
            "Review generated registrant mapping for this Flutter version")
    data["packages"].append({
        "name": "ferry_generated", "rootUri": "../app/.dart_tool/flutter_build/",
        "packageUri": "./", "languageVersion": "3.11",
    })
    modified = json.dumps(data, ensure_ascii=False, indent=2).encode("utf-8")
    try:
        config.write_bytes(modified)
        yield
    finally:
        if config.read_bytes() == modified:
            config.write_bytes(original)


def check_paths(directory):
    roots = [path for path, _ in build_roots(os.environ)]
    bad = []
    for path in directory.rglob("*"):
        if not path.is_file() or path.suffix.lower() not in (".exe", ".dll", ".so"):
            continue
        data = path.read_bytes().lower()
        for folder in roots:
            if any(form.lower().encode(encoding) in data for form in {str(folder), folder.as_posix()}
                   for encoding in ("utf-8", "utf-16-le")):
                bad.append(path.name)
                break
    require(not bad, "Local build path detected in " + ", ".join(bad))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--offline", action="store_true")
    args = parser.parse_args()
    flutter = shutil.which("flutter")
    require(os.name == "nt" and flutter, "Windows with Flutter on PATH is required")
    env = environment(args.offline)
    before = locked(DESKTOP)
    subprocess.run([flutter, "pub", "get", *(["--offline"] if args.offline else [])],
                   cwd=DESKTOP, env=env, check=True)
    require(before == locked(DESKTOP), "Dependency versions, hashes or Git revisions changed")
    with registrant_package():
        subprocess.run([flutter, "build", "windows", "--release", "--no-pub"],
                       cwd=DESKTOP / "app", env=env, check=True)
    require((RELEASE / "Ferry.exe").is_file(), "Missing executable")
    check_paths(RELEASE)
    print("Windows release build passed local path checks.")


if __name__ == "__main__":
    main()
