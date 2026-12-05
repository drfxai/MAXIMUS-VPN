"""Tests for downloadable-manifest.py: python3 -m unittest discover -s scripts/engines -p 'test_*.py' -v"""
import gzip
import hashlib
import importlib.util
import json
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("dlm", HERE / "downloadable-manifest.py")
dlm = importlib.util.module_from_spec(spec)
spec.loader.exec_module(dlm)


def fake_elf(abi: str, body: bytes) -> bytes:
    klass, machine = dlm.ELF[abi]
    header = bytearray(20)
    header[:4] = b"\x7fELF"
    header[4] = klass
    header[5] = 1
    header[18:20] = machine.to_bytes(2, "little")
    return bytes(header) + body


class ManifestTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def write(self, abi, name, data):
        path = self.root / abi / f"lib{name}.so"
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)
        return path

    def test_pins_both_the_download_and_the_program(self):
        data = fake_elf("arm64-v8a", b"engine" * 1000)
        self.write("arm64-v8a", "mihomo", data)
        manifest, files = dlm.build("V1.2.3", 7, "drfxai/MAXIMUS-VPN", self.root, ["mihomo"], ["arm64-v8a"])
        (entry,) = manifest["engines"]
        self.assertEqual(manifest["schema"], 1)
        self.assertEqual(entry["sha256"], hashlib.sha256(data).hexdigest())
        self.assertEqual(entry["size"], len(data))
        packed = files[entry["url"].rsplit("/", 1)[1]]
        self.assertEqual(gzip.decompress(packed), data)
        self.assertEqual(entry["download_sha256"], hashlib.sha256(packed).hexdigest())
        self.assertEqual(entry["download_size"], len(packed))
        self.assertTrue(entry["url"].startswith("https://github.com/drfxai/MAXIMUS-VPN/releases/download/engines-V1.2.3/MaximusEngine-mihomo-arm64-v8a-"))
        self.assertEqual(manifest["release"], "V1.2.3")
        self.assertEqual(entry["version"], "V1.2.3+7")
        json.dumps(manifest)

    def test_engines_live_on_the_companion_release(self):
        self.assertEqual(dlm.engines_release("V1.0.7"), "engines-V1.0.7")
        self.write("arm64-v8a", "soar", fake_elf("arm64-v8a", b"c" * 100))
        manifest, _ = dlm.build("V1.0.7", 9, "drfxai/MAXIMUS-VPN", self.root, ["soar"], ["arm64-v8a"])
        for e in manifest["engines"]:
            self.assertIn("/releases/download/engines-V1.0.7/", e["url"])
            self.assertNotIn("/releases/download/V1.0.7/", e["url"])
        with self.assertRaises(AssertionError):
            dlm.engines_release("engines-V1.0.7")

    def test_same_program_gives_the_same_asset(self):
        data = fake_elf("x86_64", b"x" * 5000)
        self.write("x86_64", "soar", data)
        _, a = dlm.build("V1.0.0", 1, "o/r", self.root, ["soar"], ["x86_64"])
        _, b = dlm.build("V1.0.0", 2, "o/r", self.root, ["soar"], ["x86_64"])
        self.assertEqual(a, b)

    def test_refuses_a_missing_engine_or_the_wrong_abi(self):
        self.write("arm64-v8a", "dnstt", fake_elf("x86_64", b"y"))
        with self.assertRaises(AssertionError):
            dlm.build("V1.0.0", 1, "o/r", self.root, ["dnstt"], ["arm64-v8a"])
        with self.assertRaises(AssertionError):
            dlm.build("V1.0.0", 1, "o/r", self.root, ["usque"], ["arm64-v8a"])

    def test_refuses_bad_tags_and_repos(self):
        self.write("arm64-v8a", "soar", fake_elf("arm64-v8a", b"z"))
        for tag, repo in (("1.0", "o/r"), ("V1.0.0/../x", "o/r"), ("V1.0.0", "o/r/x"), ("V1.0.0", "o r")):
            with self.assertRaises(AssertionError):
                dlm.build(tag, 1, repo, self.root, ["soar"], ["arm64-v8a"])

    def test_the_repository_lists_agree(self):
        names = dlm.downloadable()
        core = {"singbox", "psiphon", "aether", "serverless", "byedpi", "lyrebird", "tor", "amneziawg", "amneziawg_android"}
        self.assertFalse(core & set(names), "core engines must stay inside the APK")
        check_apk = (HERE.parent / "check-apk.py").read_text()
        for name in names:
            self.assertIn(f'"{name}"', check_apk)
        self.assertEqual(set(dlm.engine_abis()), set(dlm.ELF))


if __name__ == "__main__":
    unittest.main()
