"""检查性能脚本能辨认串图，且不依赖 multipart 的线性顺序。"""
import hashlib
import json
import unittest

from avatars import member_refs, verify_batch


class AvatarCheck(unittest.TestCase):
    def setUp(self):
        self.fixtures = {}
        self.entries = []
        for i in (1, 2):
            ref = f"ref{i}"
            digest = hashlib.sha256(bytes([i])).hexdigest()
            self.fixtures[ref] = dict(name=f"user{i}", version="1", refId=ref, sha256=digest)
            self.entries.append(dict(refId=ref, part=str(i), bytes=1, version="1", status="OK", contentType="image/png"))

    def check(self, parts):
        body = bytearray(b'--b\r\nContent-Disposition: form-data; name="manifest"\r\n\r\n')
        body.extend(json.dumps(dict(size="SMALL", items=self.entries)).encode())
        for name, value in parts:
            body.extend(f'\r\n--b\r\nContent-Disposition: form-data; name="{name}"\r\nContent-Type: image/png\r\n\r\n'.encode())
            body.append(value)
        body.extend(b"\r\n--b--\r\n")
        verify_batch("multipart/form-data; boundary=b", bytes(body), ["ref1", "ref2"], self.fixtures)

    def test_identity_and_contents(self):
        self.check([(2, 2), (1, 1)])
        for bad in ([(1, 2), (2, 1)], [(1, 1), (1, 2)], [(1, 1), (2, 2), (3, 3)]):
            with self.assertRaises(ValueError):
                self.check(bad)
        self.entries[0]["version"] = "2"
        with self.assertRaises(ValueError):
            self.check([(1, 1), (2, 2)])

    def test_member_binding(self):
        member = dict(id="123", displayName="user1", avatar=dict(refId="ref1", version="1"))
        expected = {"123": self.fixtures["ref1"]}
        self.assertEqual(["ref1"], member_refs([dict(record=member)], expected))
        member["avatar"]["refId"] = "ref2"
        with self.assertRaises(ValueError):
            member_refs([dict(record=member)], expected)


if __name__ == "__main__":
    unittest.main()
