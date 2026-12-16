import contextlib
import io
import json
from pathlib import Path
import tempfile
import unittest
import zipfile

from civ import pack


class PackTests(unittest.TestCase):
    def setUp(self):
        root = Path(__file__).resolve().parents[2] / "runs"
        root.mkdir(exist_ok=True)
        tmp = tempfile.TemporaryDirectory(dir=root)
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.mods = self.root / "mods"
        self.mods.mkdir()

    def jar(self, name, descriptor, payload=b""):
        with zipfile.ZipFile(self.mods / name, "w") as archive:
            if descriptor is not None:
                archive.writestr(zipfile.ZipInfo("fabric.mod.json"), descriptor)
            archive.writestr(zipfile.ZipInfo("data.bin"), payload)

    def test_inventory_and_reproducibility(self):
        descriptor = b'\xef\xbb\xbf{"id":"sample","version":"2","environment":"client","schemaVersion":1}'
        self.jar("test.jar", descriptor, b"one")
        (self.mods / "inactive").mkdir()
        (self.mods / "inactive/other.jar").touch()
        (self.mods / "off.jar.disabled").touch()
        before = pack.inventory(self.mods)
        self.assertEqual(len(before["jars"]), 1)
        item = before["jars"][0]
        self.assertEqual((item["id"], item["version"], item["environment"]), ("sample", "2", "client"))
        elsewhere = self.root / "other"
        elsewhere.mkdir()
        (elsewhere / "test.jar").write_bytes((self.mods / "test.jar").read_bytes())
        self.assertEqual(pack.inventory(elsewhere), before)
        self.jar("test.jar", descriptor, b"two")
        after = pack.inventory(self.mods)
        self.assertNotEqual(before["fingerprint"], after["fingerprint"])
        self.assertEqual(item["bytes"], after["jars"][0]["bytes"])

    def test_descriptor_fallbacks(self):
        self.jar("relaxed.jar", '{"id":"a","version":"2","description":"line\nbreak"}')
        self.jar("legacy.jar", '{"id":"b","version":"2","side":"server"}')
        self.jar("missing.jar", None)
        self.jar("bad.jar", "invalid")
        self.jar("large.jar", b"x" * (2**20 + 1))
        (self.mods / "corrupt.jar").write_bytes(b"not a zip")
        by_name = {item["file"]: item for item in pack.inventory(self.mods)["jars"]}
        self.assertEqual(by_name["relaxed.jar"]["status"], "relaxed-json")
        self.assertEqual(by_name["legacy.jar"]["environment"], "server")
        for name in ("missing.jar", "bad.jar", "large.jar", "corrupt.jar"):
            self.assertEqual(by_name[name]["environment"], "unknown")
            self.assertEqual(len(by_name[name]["sha256"]), 64)

    def test_cli_and_tamper_detection(self):
        self.jar("first.jar", '{"id":"first","version":"1"}')
        before, after = self.root / "before.json", self.root / "after.json"
        with contextlib.redirect_stdout(io.StringIO()) as output:
            self.assertEqual(pack.main(["scan", str(self.mods), "--out", str(before)]), 0)
            self.jar("second.jar", '{"id":"first","version":"2"}')
            self.assertEqual(pack.main(["scan", str(self.mods), "--out", str(after)]), 0)
            self.assertEqual(pack.main(["summary", str(after), "--details"]), 0)
            self.assertEqual(pack.main(["compare", str(before), str(before)]), 0)
            self.assertEqual(pack.main(["compare", str(before), str(after)]), 1)
        self.assertIn("duplicate ID", output.getvalue())
        self.assertIn("+ second.jar", output.getvalue())
        tampered = json.loads(before.read_text())
        tampered["jars"][0]["version"] = "999"
        before.write_text(json.dumps(tampered))
        with self.assertRaisesRegex(ValueError, "fingerprint"):
            pack.read_manifest(before)
        with contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
            pack.main(["scan", str(self.mods), "--out", str(self.mods / "write.json")])
        self.assertFalse((self.mods / "write.json").exists())
