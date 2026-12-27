"""Local release tooling checks. No network, device or running application required."""
import errno
import io
from pathlib import Path
from tempfile import TemporaryDirectory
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
        self.assertEqual("0.5.0", release.version())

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
            release.android("0.5.0", "a" * 64)

    def test_packaged_bytes_equal_checked_payload(self):
        assets = {"Ferry.exe": b"app", "licenses/COMPONENTS.tsv": b"credits"}
        with patch.object(release, "release_assets", return_value=assets), patch("sys.stdout", io.StringIO()):
            data = release.windows("0.5.0")
        with zipfile.ZipFile(io.BytesIO(data)) as archive:
            for key, value in assets.items():
                self.assertEqual(value, archive.read("Ferry-0.5.0/" + key))


if __name__ == "__main__":
    unittest.main()
