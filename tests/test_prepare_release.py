"""Verify the distributable catalog and guard against shipping stale output."""
import hashlib
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location("prepare_release", ROOT / "scripts/prepare_release.py")
RELEASE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(RELEASE)


class ReleaseTest(unittest.TestCase):
    def test_all_jars_are_published_but_only_python_is_cataloged(self):
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory) / "release"
            RELEASE.prepare("v9.9.9", output)
            catalog = json.loads((output / "plugins.json").read_text(encoding="utf-8"))
            self.assertEqual(catalog["schema"], 1)
            self.assertEqual(catalog["release"], "v9.9.9")
            expected = {"file-browser.jar", "tvbox.jar", "python-arm32.jar", "python-arm64.jar",
                        "bl.jar", "plugins.json"}
            if (ROOT / "plugins/tvbus/dist/tvbus.jar").is_file():
                expected.add("tvbus.jar")
            self.assertEqual([(p["id"], p["kind"]) for p in catalog["plugins"]], [("python", "python")])
            self.assertEqual({p.name for p in output.iterdir()}, expected)
            runtime_abis = {"python-arm32.jar": "armeabi-v7a", "python-arm64.jar": "arm64-v8a"}
            listed = []
            for plugin in catalog["plugins"]:
                for artifact in plugin["artifacts"]:
                    name = artifact["file"]
                    listed.append(name)
                    self.assertEqual(artifact["abis"], [runtime_abis[name]])
                    self.assertEqual(artifact["url"], f"{RELEASE.RELEASES}download/v9.9.9/{name}")
                    data = (output / artifact["file"]).read_bytes()
                    self.assertEqual(len(data), artifact["bytes"])
                    self.assertEqual(hashlib.sha256(data).hexdigest(), artifact["sha256"])
                    self.assertEqual(hashlib.md5(data).hexdigest(), artifact["md5"])
            self.assertCountEqual(listed, runtime_abis.keys())

    def test_nonempty_output_is_rejected_without_modifying_files(self):
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory)
            stale = output / "old-installer.apk"
            stale.write_bytes(b"old output")
            with self.assertRaisesRegex(ValueError, "must be empty"):
                RELEASE.prepare("v9.9.9", output)
            self.assertEqual(stale.read_bytes(), b"old output")
            self.assertEqual(list(output.iterdir()), [stale])


if __name__ == "__main__":
    unittest.main()
