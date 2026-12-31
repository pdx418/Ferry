"""Local release tooling checks. No network, device or running application required."""
import errno
from hashlib import sha256
import io
from pathlib import Path
import re
from tempfile import TemporaryDirectory
import tomllib
import unittest
from unittest.mock import patch
import zipfile

import build_windows as win
import check_desktop as desktop
import package_release as release
import release_notices as notices


class ReleaseTest(unittest.TestCase):
    def test_blocked_ipv6_does_not_remove_other_tests(self):
        with patch.object(desktop, "echo", side_effect=[None, PermissionError(errno.EACCES, "denied")]), \
             patch("sys.argv", ["check_desktop", "--probe-only"]), patch("sys.stdout", io.StringIO()):
            self.assertEqual(2, desktop.main())
        groups = list(desktop.commands(False, True))
        self.assertIn("v2_server", groups[1])
        self.assertIn("test_register_over_ipv6", groups[1])
        self.assertIn("lists_paired_devices_without_error", groups[0])
        self.assertIn("subnet_scan_finishes_when_events_are_not_consumed", groups[1])
        self.assertNotIn("test_register_over_ipv6", list(desktop.commands(True, False))[1])

    def test_unknown_socket_failure_is_never_skipped(self):
        with patch.object(desktop, "echo", side_effect=[None, OSError(errno.EIO, "failure")]), \
             patch("sys.stdout", io.StringIO()), self.assertRaises(OSError):
            desktop.probe()

    def test_registered_versions_and_revision_sources_are_pinned(self):
        versions = notices.locked(notices.DESKTOP)
        external = {(name, info[1]) for name, info in versions.items() if info[0] in ("git", "hosted")}
        self.assertEqual(external, {(row[0], row[1]) for row in notices.inventory("dart")})
        for source, _, digest, ref in versions.values():
            if source == "git":
                self.assertRegex(ref, "^[0-9a-f]{40}$")
            if source == "hosted":
                self.assertRegex(digest, "^[0-9a-f]{64}$")
        self.assertEqual("0.6.0", release.version())

    def test_android_credits_cover_locked_packages_and_match_text_digests(self):
        cargo = tomllib.loads((notices.DESKTOP / "Cargo.lock").read_text("utf-8"))
        locked = {(p["name"], p["version"]) for p in cargo["package"] if p.get("source")}
        rust = {(name, version) for name, version, *_ in notices.inventory("rust-android")}
        self.assertTrue(rust <= locked)
        self.assertIn(("jni", "0.22.4"), rust)
        android = {(name, version) for name, version, *_ in notices.inventory("android")}
        self.assertIn(("com.google.zxing:core", "3.5.3"), android)
        self.assertIn(("com.journeyapps:zxing-android-embedded", "4.3.0"), android)
        index = notices.inventory("android/COMPONENTS")
        expected = {f"Rust/{name} {version}" for name, version in rust}
        expected.update(f"Android/{name} {version}" for name, version in android)
        self.assertEqual(expected, {row[0].split(" (")[0] for row in index})
        source = notices.ROOT / "licenses/android/LICENSE-TEXTS.txt"
        document = source.read_text("utf-8")
        self.assertFalse(document.endswith("\n\n"))
        parts = re.split(r"\n\n--- ([0-9a-f]{64}) ---\n", document)
        self.assertEqual({row[3] for row in index}, set(parts[1::2]))
        for key, body in zip(parts[1::2], parts[2::2], strict=True):
            self.assertEqual(key, sha256(body.encode("utf-8")).hexdigest())

    def test_android_runtime_uses_all_targets_and_excludes_unrelated_workspace_crates(self):
        packages = {(n, "1.0.0"): {} for n in ("arm64", "arm32", "intel", "desktop")}
        trees = [f"ferry_remote v0.6.0 (workspace)\n{name} v1.0.0\n{name} v1.0.0 (*)\n"
                 for name in ("arm64", "arm32", "intel")]
        with patch.object(notices, "rust_packages", return_value=packages), \
             patch.object(notices.subprocess, "check_output", side_effect=trees) as tree:
            actual = notices.android_packages()
        self.assertEqual(set(packages) - {("desktop", "1.0.0")}, actual.keys())
        targets = set()
        for call in tree.call_args_list:
            cmd = call.args[0]
            self.assertIn("normal,no-proc-macro", cmd)
            self.assertIn("--locked", cmd)
            self.assertIn("--offline", cmd)
            targets.add(cmd[cmd.index("--target") + 1])
        self.assertEqual({"aarch64-linux-android", "armv7-linux-androideabi", "x86_64-linux-android"}, targets)

    @staticmethod
    def apk_assets():
        files = {"assets/ferry-licenses/" + Path(name).name: (release.ROOT / name).read_bytes()
                 for name in release.ANDROID_NOTICES}
        for abi, bits, machine in (("arm64-v8a", 2, 183), ("armeabi-v7a", 1, 40), ("x86_64", 2, 62)):
            files[f"lib/{abi}/libferry_remote.so"] = b"\x7fELF" + bytes([bits, 1]) + bytes(10) + bytes([3, 0, machine, 0])
        return files

    @staticmethod
    def verify_apk(files, duplicate=None):
        stream = io.BytesIO()
        with zipfile.ZipFile(stream, "w") as archive:
            for name, data in files.items():
                archive.writestr(name, data)
            if duplicate:
                archive.writestr(duplicate, files[duplicate])
        with zipfile.ZipFile(stream) as archive:
            release.verify_android_assets(archive)

    def test_apk_rejects_missing_stale_or_wrong_abi_assets(self):
        files = self.apk_assets()
        self.verify_apk(files)
        for name in ("assets/ferry-licenses/rust-android.tsv", "assets/ferry-licenses/LICENSE-TEXTS.txt",
                     "assets/ferry-licenses/COMPONENTS.tsv", "lib/armeabi-v7a/libferry_remote.so"):
            with self.subTest(missing=name), self.assertRaises(ValueError):
                self.verify_apk({path: data for path, data in files.items() if path != name})
        with self.assertRaisesRegex(ValueError, "Stale APK notice"):
            self.verify_apk(files | {"assets/ferry-licenses/LICENSE-TEXTS.txt": b"stale"})
        with self.assertRaisesRegex(ValueError, "Wrong Android native library"):
            self.verify_apk(files | {"lib/arm64-v8a/libferry_remote.so": files["lib/x86_64/libferry_remote.so"]})

    def test_scanner_assets_are_present_once_and_match_the_source_files(self):
        files = self.apk_assets()
        for filename in ("SCANNER-LICENSE.txt", "SCANNER-NOTICE.txt"):
            name = "assets/ferry-licenses/" + filename
            source = "android/app/src/main/" + name
            self.assertIn(source, release.ANDROID_NOTICES)
            self.assertEqual((release.ROOT / source).read_bytes(), files[name])
            with self.subTest(missing=name), self.assertRaisesRegex(ValueError, "Review APK notice list"):
                self.verify_apk({key: value for key, value in files.items() if key != name})
            with self.subTest(changed=name), self.assertRaisesRegex(ValueError, "Stale APK notice"):
                self.verify_apk(files | {name: files[name] + b"!"})
            with self.subTest(duplicate=name), self.assertWarnsRegex(UserWarning, "Duplicate name"), \
                 self.assertRaisesRegex(ValueError, "Duplicate APK entry"):
                self.verify_apk(files, duplicate=name)
        with self.assertRaisesRegex(ValueError, "Review APK notice list"):
            self.verify_apk(files | {"assets/ferry-licenses/SCANNER-OTHER.txt": b"unexpected"})

    def test_only_original_credits_are_deduplicated(self):
        texts = notices.Notices()
        texts.add("A", "source1", "LICENSE", "terms\r\n")
        texts.add("B", "source2", "LICENSE", "terms\n")
        texts.add("C", "source3", "NOTICE", "different terms")
        self.assertEqual(2, len(texts.texts))
        self.assertEqual(3, len(texts.index))

    def test_unexpected_output_or_local_debug_path_blocks_packaging(self):
        with TemporaryDirectory(dir=notices.ROOT) as directory:
            root = Path(directory)
            (root / "local.log").write_text("unused", encoding="utf-8")
            with patch.object(release, "RELEASE", root), self.assertRaisesRegex(ValueError, "portable directory"):
                release.release_assets()
            (root / "binary.dll").write_bytes(str(win.ROOT).encode("utf-16-le"))
            with self.assertRaisesRegex(ValueError, "Local build path"):
                win.check_paths(root)

    def test_unknown_signer_stops_before_packaging(self):
        report = "Signer #1 certificate SHA-256 digest: " + "b" * 64
        with patch.dict("os.environ", {"JAVA_HOME": ".", "ANDROID_HOME": "."}), \
             patch.object(release, "command", return_value=report), \
             self.assertRaisesRegex(ValueError, "certificate"):
            release.android("0.6.0", "a" * 64)

    def test_packaged_bytes_equal_checked_payload(self):
        assets = {"Ferry.exe": b"app", "licenses/COMPONENTS.tsv": b"credits"}
        with patch.object(release, "release_assets", return_value=assets), patch("sys.stdout", io.StringIO()):
            data = release.windows("0.6.0")
        with zipfile.ZipFile(io.BytesIO(data)) as archive:
            for key, value in assets.items():
                self.assertEqual(value, archive.read("Ferry-0.6.0/" + key))


if __name__ == "__main__":
    unittest.main()
