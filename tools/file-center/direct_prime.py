"""纯业务连续基线后的独立头像预热。不能替代冷读、准备档或完整预热。"""

import argparse
import asyncio
import json
from pathlib import Path

from direct_campaign import CACHES
from direct_cold import CROSS_IAM, probe
from direct_counts import EMPTY, verify_storage, verify_totals
from direct_gates import check_auth_split
from direct_slo import LIMITS, require

PAGES = (0, 1, 2, 3) * 2


def verify_pages(rows, deployment, cache):
    require(deployment in LIMITS and cache in CACHES, "预热规格无效")
    require(tuple(r["kind"] for r in rows) == PAGES, "四页必须分别加载及复核")
    counts = {
        "members": 0,
        "bootstrap": 0,
        "linked": 0,
        "photos": 1,
        "directory": 0,
        "download": 0,
        "public": 0,
    }
    for row in rows:
        metrics = row["metrics"]
        if deployment == "enhanced":
            check_auth_split(metrics)
            require(all(metrics.get(k) == 0 for k in CROSS_IAM), "IAM 跨池")
        else:
            require("fileAccess" not in metrics, "标准版不应有专池计数")
        totals = {"access": metrics["authorityTotal"], "bff": metrics["businessBff"], **metrics}
        verify_totals(totals, counts, "warm")
    # 低命中按完整轮次统计，和压力窗一致。单页可能仍在缓存中。
    metrics = {k: sum(r["metrics"][k] for r in rows[4:]) for k in ("gets", "hits", *EMPTY)}
    verify_storage(metrics, 4, cache)


async def prime(folder, output, deployment, cache):
    rows = []
    with output.open("x") as stream:
        for page in PAGES:
            data = await probe(folder, page=page, require_empty=False, split=deployment == "enhanced")
            row = {"kind": page, "metrics": data}
            print(json.dumps(row), file=stream, flush=True)
            rows.append(row)
    verify_pages(rows, deployment, cache)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("fixture", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--deployment", choices=tuple(LIMITS), required=True)
    parser.add_argument("--cache", choices=tuple(CACHES), required=True)
    args = parser.parse_args()
    asyncio.run(prime(args.fixture, args.output, args.deployment, args.cache))
