"""只使用临时生成材料检查初装与双读预装。"""
import base64
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from field_keys import prepare, ROOT


class FieldKeysTest(unittest.TestCase):
    def test_private_and_staged(self):
        with TemporaryDirectory() as folder:
            first, staged = Path(folder) / "first", Path(folder) / "staged"
            prepare(first, "test:isolated", "AES256GCM")
            with self.assertRaises(FileExistsError):
                prepare(first, "test:isolated", "SM4GCM")
            with self.assertRaises(ValueError):
                prepare(staged, "prod:elsewhere", "SM4GCM", "d2", first)
            with self.assertRaises(ValueError):
                prepare(staged, "test:isolated", "SM4GCM", "d1", first)
            prepare(staged, "test:isolated", "SM4GCM", "d2", first)
            distinct = set()
            for name in ("iam.json", "member.json"):
                old = json.loads((first / name).read_text())
                new = json.loads((staged / name).read_text())
                self.assertEqual(0o600, (staged / name).stat().st_mode & 0o777)
                self.assertEqual("d1", new["active"])
                self.assertEqual(old["indexKey"], new["indexKey"])
                self.assertEqual(old["keys"]["d1"], new["keys"]["d1"])
                self.assertEqual(16, len(base64.b64decode(new["keys"]["d2"]["key"])))
                distinct.update([new["indexKey"], new["keys"]["d1"]["key"], new["keys"]["d2"]["key"]])
            self.assertEqual(6, len(distinct))
        with self.assertRaises(ValueError):
            prepare(ROOT / "unsafe", "test:isolated", "SM4GCM")
