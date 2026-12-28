"""只读盘点单个 Redis 实例或分片。只输出固定类别与计数，不取值、不输出实键。"""
import argparse
import json
import math
import os
import random
import re
import sys
import time
from collections import Counter, defaultdict

import redis


LKG = {
    b"in:credential:policy:lkg", b"in:sec:account:policy:lkg", b"in:sec:policy:lkg:snapshot",
    b"in:sec:lf:policy:lkg", b"in:sec:session:concurrency:lkg",
}
HOT = {
    b"in:credential:configs:all", b"in:sec:account:policy:snapshot", b"in:sec:policy:snapshot",
    b"in:sec:lf:policy:snapshot", b"in:sec:session:concurrency",
}
PREFIXES = (
    b"replay:crypto:", b"replay:", b"vc_details:code:sms:", b"vc_details:code:email:",
    b"vc_details:code:", b"vc_details:sms:rate:", b"vc_details:sms:check:", b"vc_details:sms:",
    b"vc_details:email:", b"vc_details:captcha:", b"RUNNING:CAPTCHA:second-", b"RUNNING:CAPTCHA:",
    b"in:gw:vc:pass:", b"in:gw:violation:", b"in:gw:bl:tmp:", b"in:sec:account:locked:uid:",
    b"in:sec:account:locked:name:", b"in:sec:lf:ip:", b"in:sec:lf:dv:", b"in:sec:lf:cl:",
    b"in:sec:lf:ui-ip:", b"in:client_details:", b"in:iam:fields-v3:", b"in:iam:authorization:",
    b"in:auth:snapshot:",
)
LEGACY = (b"oauth2:auth:", b"oauth2:token:", b"token:sid:", b"token:jti:", b"token:user:",
          b"online:user:", b"session:ip:", b"in:security_context:")
BFF = re.compile(rb"in:bff:v2:\{[^}]+}:(projection|binding-current|binding|tx|session|active|delivered|cleanup-due|cleanup-lease|cleanup)(?::|$)")
PROTECTED = (b"oauth2:consent:", b"in:security:jwk:")
SAMPLE = 4096


def classify(key):
    if key in LKG:
        return key.decode(), "lkg"
    if key in HOT:
        return key.decode(), "ttl"
    if key == b"in:client_details:list":
        return "in:client_details:list", "ttl"
    if key == b"session:online:registry":
        return "session:online:registry", "legacy"
    for prefix in PROTECTED + PREFIXES + LEGACY:
        if key.startswith(prefix):
            kind = "protected" if prefix in PROTECTED else "legacy" if prefix in LEGACY else "ttl"
            return prefix.decode() + "*", kind
    match = BFF.match(key)
    if match:
        item = match[1].decode()
        kind = "protected" if item.startswith("cleanup") else "ttl" if item == "projection" else "legacy"
        return "in:bff:v2:{app}:" + item, kind
    if key.startswith((b"in:credential:", b"in:sec:", b"in:bff:v2:", b"in:gw:", b"vc_details:", b"oauth2:")):
        return "unclassified_security", "review"
    return None


class Aggregate:
    def __init__(self):
        self.types = Counter()
        self.gone = self.persistent = self.size = self.expiring = 0
        self.sample = []

    def add(self, type_name, ttl, size):
        if ttl == -2 or type_name == b"none" or size is None:
            self.gone += 1
            return
        self.size += size
        self.types[type_name.decode()] += 1
        if ttl == -1:
            self.persistent += 1
            return
        self.expiring += 1
        if self.expiring <= SAMPLE:
            self.sample.append(ttl)
        else:
            index = random.randrange(self.expiring)
            if index < SAMPLE:
                self.sample[index] = ttl

    def report(self, kind):
        sample = sorted(self.sample)
        quantiles = {f"p{q}": sample[math.ceil(q * len(sample) / 100) - 1] for q in (50, 95, 99)} if sample else {}
        return dict(kind=kind, types=self.types, present=sum(self.types.values()), gone=self.gone,
                    persistent=self.persistent, memory_bytes=self.size, sample_count=len(sample), pttl_ms=quantiles)


def inventory(client, critical, batch=64, pause=0.1):
    groups = defaultdict(Aggregate)
    cursor = 0
    while True:
        cursor, keys = client.scan(cursor=cursor, count=batch)
        # COUNT 仅是提示。即使一个游标页很大，也限制流水线大小。
        for offset in range(0, len(keys), batch):
            pipe = client.pipeline(transaction=False)
            families = []
            for key in keys[offset:offset + batch]:
                family = classify(key)
                if family:
                    families.append(family)
                    pipe.type(key).pttl(key).memory_usage(key, samples=5)
            replies = iter(pipe.execute())
            for family in families:
                groups[family].add(next(replies), next(replies), next(replies))
            time.sleep(pause)
        if cursor == 0:
            break
        if not keys:
            time.sleep(pause)

    memory, stats = client.info("memory"), client.info("stats")
    capacity = {name: memory[name] for name in ("maxmemory_policy", "maxmemory", "used_memory")}
    capacity["evicted_keys"] = stats["evicted_keys"]
    alerts = []
    if critical:
        if capacity["maxmemory_policy"] != "noeviction":
            alerts.append("eviction_policy")
        if capacity["evicted_keys"]:
            alerts.append("check_eviction_history")
        if not capacity["maxmemory"]:
            alerts.append("verify_external_capacity_limit")
        elif capacity["used_memory"] >= capacity["maxmemory"] * 0.8:
            alerts.append("capacity_above_80_percent")
    families = {}
    for (name, kind), group in sorted(groups.items()):
        families[name] = group.report(kind)
        if group.persistent and kind not in ("lkg", "protected"):
            alerts.append("missing_ttl:" + name)
        if kind == "lkg" and group.expiring:
            alerts.append("expiring_lkg:" + name)
        if kind in ("protected", "review", "legacy"):
            alerts.append("owner_review:" + name)
    return dict(capacity=capacity, families=families, alerts=alerts)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--critical", action="store_true", help="同时检查关键实例容量与淘汰策略")
    parser.add_argument("--batch", type=int, default=64, choices=range(1, 129), metavar="1..128")
    args = parser.parse_args()
    try:
        client = redis.Redis.from_url(os.environ["INGOT_INVENTORY_REDIS_URL"], socket_timeout=5,
                                      socket_connect_timeout=5, decode_responses=False)
        report = inventory(client, args.critical, batch=args.batch)
    except (redis.RedisError, OSError, KeyError, ValueError, TypeError):
        print("盘点不完整，请核对实例、分片、访问权限和连接参数。", file=sys.stderr)
        return 2
    print(json.dumps(report, sort_keys=True, indent=2))
    return int(bool(report["alerts"]))


if __name__ == "__main__":
    sys.exit(main())
