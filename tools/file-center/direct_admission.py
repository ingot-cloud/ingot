"""本机直连 H1 的四批边界诊断。与健康负载隔开，不自动重试任何拒绝。"""

import argparse
import asyncio
import json
import ssl
import time
from collections import Counter
from pathlib import Path

import aiohttp
from affinity import affinity
from avatars import verify_batch
from direct_affinity import LOADS, check_group, layout_file
from direct_cold import metric_session, snapshot
from direct_counts import KINDS, verify_totals
from direct_load import load
from direct_slo import require

PLAN = (4, 5, 1)


async def probe(folder, out):
    h, _, avatars, pages, *_ = load(folder)
    expected = {x["refId"]: x for x in avatars.values()}
    ctx = ssl.create_default_context(cafile=str(folder / "ca.crt"))
    async with (
        aiohttp.ClientSession(
            connector=aiohttp.TCPConnector(ssl=ctx),
            cookie_jar=aiohttp.DummyCookieJar(),
            timeout=aiohttp.ClientTimeout(total=10),
        ) as client,
        metric_session(ctx, partitioned=True) as metrics,
    ):

        async def batch(i, start):
            refs = pages[i % 4]
            sent = time.monotonic_ns() - start
            async with client.post(
                "https://127.0.0.1:19504/api/file/v1/thumbnails/batch",
                headers={**h, "Sec-Fetch-Mode": "cors"},
                json={"refIds": refs, "size": "SMALL"},
                allow_redirects=False,
            ) as response:
                data = await response.read()
                done = time.monotonic_ns() - start
                valid = False
                if response.status == 200:
                    verify_batch(response.headers["Content-Type"], data, refs, expected)
                    valid = True
                elif response.status == 429:
                    valid = (
                        response.headers.get("Retry-After") == "3"
                        and json.loads(data)["code"] == "FileThrottled"
                    )
                return [response.status, valid and response.version == aiohttp.HttpVersion11, sent, done]

        for count in PLAN:
            before = await snapshot(metrics)
            wall, start = time.time(), time.monotonic_ns()
            responses = await asyncio.gather(*(batch(i, start) for i in range(count)))
            end = time.time()
            after = await snapshot(metrics)
            delta = {k: after[k] - before[k] for k in before}
            row = {"window": [wall, end], "responses": responses, "counters": delta}
            print(json.dumps(row), file=out, flush=True)


def verify(rows, rejections):
    """rejections 只含本次探测的 Nginx 头像拒绝行，时间为秒，精度为毫秒。"""
    require(len(rows) == len(PLAN) and len(rejections) == 1, "需要三轮独立采样及一条入口拒绝记录")
    stamp, kind, code, _, upstream, connect, headers, limit = rejections[0].split()
    require(
        (kind, code, upstream, connect, headers, limit) == ("photo", "429", "-", "-", "-", "REJECTED"),
        "无法证实在转发前被入口限流",
    )
    previous = 0
    for n, row in zip(PLAN, rows, strict=True):
        start, end = row["window"]
        require(previous < start < end, "采样重叠")
        previous = end
        data = row["responses"]
        require(len(data) == n and all(ok is True and 0 <= a < b for _, ok, a, b in data), "响应验证失败")
        require(max(x[2] for x in data) < min(x[3] for x in data), "未形成并发")
        accepted = min(n, 4)
        if n == 5:
            require(start - 0.001 <= float(stamp) <= end + 0.001, "入口记录与拒绝轮次不匹配")
        require(
            Counter(x[0] for x in data) == Counter({200: accepted, 429: n - accepted}),
            "四批边界或释放后恢复不符",
        )
        counts = dict.fromkeys(("members", "bootstrap", "linked", *KINDS), 0)
        counts["photos"] = accepted
        delta = row["counters"]
        verify_totals(
            {**delta, "access": delta["authorityTotal"], "bff": delta["businessBff"]}, counts, "hot"
        )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("file", type=Path)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--fixture", type=Path, help="仅用于独占的本机隔离站点")
    mode.add_argument("--rejections", type=Path, help="仅含本次探测的脱敏拒绝行")
    parser.add_argument("--layout", type=Path)
    args = parser.parse_args()
    if args.fixture:
        if args.layout:
            layout = layout_file(args.layout)
            check_group(layout, LOADS)
            affinity(layout, "fileLoad", bind=True)
        with args.file.open("x") as out:
            asyncio.run(probe(args.fixture, out))
    else:
        verify(
            [json.loads(line) for line in args.file.read_text().splitlines()],
            args.rejections.read_text().splitlines(),
        )
