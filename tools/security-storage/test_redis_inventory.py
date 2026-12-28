"""盘点工具仅以临时测试 Redis 或内存样本取证。"""
import json
import os
from pathlib import Path
import unittest
import uuid

import redis

from redis_inventory import Aggregate, HOT, LKG, classify, inventory


class InventoryTest(unittest.TestCase):
    def test_exact_allowlist(self):
        self.assertEqual(5, len(LKG))
        self.assertEqual(5, len(HOT))
        for name in LKG:
            self.assertEqual("lkg", classify(name)[1])
            self.assertEqual("review", classify(name + b":backup")[1])
        for name in HOT:
            self.assertEqual("ttl", classify(name)[1])
        self.assertIsNone(classify(b"other:unrelated"))
        self.assertEqual("legacy", classify(b"in:bff:v2:{app}:binding-current:old")[1])
        for name in (b"oauth2:consent:client:person", b"in:security:jwk:old",
                     b"in:bff:v2:{app}:cleanup", b"in:bff:v2:{app}:cleanup-due",
                     b"in:bff:v2:{app}:cleanup-lease:one"):
            self.assertEqual("protected", classify(name)[1])

    def test_disappeared_is_not_persistent(self):
        group = Aggregate()
        group.add(b"string", -2, None)
        group.add(b"string", -1, 40)
        group.add(b"string", 100, 40)
        group.add(b"string", 200, 40)
        result = group.report("ttl")
        self.assertEqual(1, result["gone"])
        self.assertEqual(1, result["persistent"])
        self.assertEqual(3, result["present"])
        self.assertEqual(120, result["memory_bytes"])
        self.assertEqual({"p50": 100, "p95": 200, "p99": 200}, result["pttl_ms"])

    @unittest.skipUnless(os.getenv("P3_REDIS_PORT"), "requires isolated Redis")
    def test_single_client_retirement_skips_conflicts_and_other_families(self):
        client = redis.Redis(host="127.0.0.1", port=int(os.environ["P3_REDIS_PORT"]), db=12)
        script = Path(__file__).with_name("retire_client_cache.lua").read_text()
        key = "in:client_details:" + str(uuid.uuid4())
        try:
            self.assertEqual(b"outside_scope", client.eval(script, 1, "oauth2:consent:a:b"))
            self.assertEqual(b"outside_scope", client.eval(script, 2, key, key))
            self.assertEqual(b"skip", client.eval(script, 1, key))
            client.set(key, "first")
            marker = client.eval(script, 1, key)
            self.assertEqual(b"first", client.get(key))
            client.set(key, "second")
            self.assertEqual(b"conflict", client.eval(script, 1, key, "apply", marker))
            marker = client.eval(script, 1, key)
            client.expire(key, 300)
            self.assertEqual(b"skip", client.eval(script, 1, key, "apply", marker))
            self.assertEqual(b"second", client.get(key))
            client.persist(key)
            self.assertEqual(b"retired", client.eval(script, 1, key, "apply", marker))
            self.assertFalse(client.exists(key))
        finally:
            client.delete(key)

    @unittest.skipUnless(os.getenv("P3_REDIS_PORT"), "requires isolated Redis")
    def test_real_scan_redacts_and_preserves_protected_and_permanent_keys(self):
        client = redis.Redis(host="127.0.0.1", port=int(os.environ["P3_REDIS_PORT"]), db=12)
        marker = str(uuid.uuid4())
        keys = ["in:client_details:" + marker, "replay:crypto:" + marker, "oauth2:consent:app:" + marker,
                "in:bff:v2:{" + marker + "}:cleanup", "in:sec:lf:policy:lkg:" + marker]
        try:
            for name in keys:
                self.assertTrue(client.set(name, marker, nx=True))
            client.pexpire(keys[1], 600000)
            report = inventory(client, True, batch=2, pause=0)
            self.assertNotIn(marker, json.dumps(report))
            self.assertIn("missing_ttl:in:client_details:*", report["alerts"])
            self.assertIn("missing_ttl:unclassified_security", report["alerts"])
            self.assertIn("owner_review:oauth2:consent:*", report["alerts"])
            self.assertNotIn("missing_ttl:oauth2:consent:*", report["alerts"])
            self.assertGreater(report["families"]["replay:crypto:*"]["pttl_ms"]["p50"], 0)
            self.assertEqual([marker.encode()] * len(keys), client.mget(keys))
        finally:
            client.delete(*keys)


if __name__ == "__main__":
    unittest.main()
