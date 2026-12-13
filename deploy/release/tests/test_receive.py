"""用 GNU tar 验证独立接收入口和发布目录的原子性。"""
import hashlib
import io
from pathlib import Path
import subprocess
import tarfile
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().parents[1] / "receive.sh"
STEM = "ingot-test"


class ReceiveTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.base = Path(tmp.name)
        self.archive = self.base / "renamed.tar.gz"
        self.destination = self.base / "destination"
        self.destination.mkdir()

    def make(self, extra=None, files=None):
        files = files or {"doc/sample.txt": b"public payload"}
        checks = "".join(f"{hashlib.sha256(body).hexdigest()}  {name}\n" for name, body in files.items())
        with tarfile.open(self.archive, "w:gz") as archive:
            for name, data in [*files.items(), ("SHA256SUMS", checks.encode())]:
                entry = tarfile.TarInfo(STEM + "/" + name)
                entry.size = len(data)
                archive.addfile(entry, io.BytesIO(data))
            if extra:
                archive.addfile(extra, io.BytesIO(b""))
        return hashlib.sha256(self.archive.read_bytes()).hexdigest()

    def receive(self, expected):
        return subprocess.run(
            ["bash", SCRIPT, self.archive, expected, self.destination], capture_output=True, check=False
        ).returncode

    def test_atomic_receive(self):
        expected = self.make()
        self.assertNotEqual(self.receive("0" * 64), 0)
        self.assertEqual(list(self.destination.iterdir()), [])
        self.assertEqual(self.receive(expected), 0)
        self.assertEqual((self.destination / STEM / "doc/sample.txt").read_bytes(), b"public payload")
        self.assertNotEqual(self.receive(expected), 0)

    def test_mysql_bind_mounts_only(self):
        script = "middleware/mysql/01-accounts.sh"
        schema = "middleware/mysql/nacos-schema.sql"
        protected = "protected/environment.tar.age"
        self.assertEqual(self.receive(self.make(files={script: b"script", schema: b"sql", protected: b"sealed"})), 0)
        root = self.destination / STEM
        for name, mode in [(script, 0o755), (schema, 0o644), (protected, 0o600), ("middleware/mysql", 0o700)]:
            self.assertEqual((root / name).stat().st_mode & 0o777, mode, name)

    def test_reject_undeclared_duplicate_or_link(self):
        link = tarfile.TarInfo(STEM + "/link")
        link.type, link.linkname = tarfile.SYMTYPE, "doc/sample.txt"
        for entry in (tarfile.TarInfo(STEM + "/extra"), tarfile.TarInfo(STEM + "/Doc/Sample.txt"), link):
            with self.subTest(entry=entry.name):
                self.assertNotEqual(self.receive(self.make(entry)), 0)
                self.assertEqual(list(self.destination.iterdir()), [])


if __name__ == "__main__":
    unittest.main()
