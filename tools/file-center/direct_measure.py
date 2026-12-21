"""仅在本机隔离站点采集 FC1 B 固定引用组的纯业务基线。输出没有身份和请求内容。"""

import argparse
import asyncio
import json
import os
import re
import ssl
import time
from pathlib import Path

import aiohttp
from affinity import wait_until
from direct_campaign import stability
from direct_slo import require

SITE = "https://tenant.localhost:19504"
API = "https://127.0.0.1:19504/api/iam/v1/"
PATHS = ("tenant/members?page=1&pageSize=50", "me/bootstrap")


def materials(folder):
    """只加载经本机登录的合成身份，不允许通过配置替换入口、代理或调用方。"""
    require(
        folder.is_dir()
        and not folder.is_symlink()
        and not folder.stat().st_mode & 0o077,
        "需要私有夹具目录",
    )

    def load(name):
        file = folder / name
        require(
            file.is_file()
            and not file.is_symlink()
            and not file.stat().st_mode & 0o077
            and file.stat().st_uid == os.getuid(),
            "材料只能由测试账户读取",
        )
        return json.loads(file.read_bytes())

    headers = load("headers")
    expected, tenant = load("rows")
    require(
        set(headers)
        == {
            "Host",
            "origin",
            "referer",
            "cookie",
            "user-agent",
            "in-ca-sig",
            "in-bff-context-version",
        }
        and headers["origin"] == SITE
        and headers["referer"] == SITE + "/"
        and headers["Host"] == "tenant.localhost:19504"
        and all(isinstance(v, str) and v for v in headers.values()),
        "请求头与测试站点不符",
    )
    require(
        isinstance(tenant, str)
        and tenant
        and len(expected) == 200
        and len({item[0] for item in expected})
        == len({item[1] for item in expected})
        == 200
        and all(len(item) == 4 and all(item) for item in expected),
        "需四页不同的已验证头像",
    )
    return headers, expected, tenant


def check(body, key, expected, tenant):
    message = json.loads(body)
    if message["code"] != "S0200":
        return False
    data = message["data"]
    if key:
        return (
            data["context"]["domain"] == "TENANT"
            and str(data["context"]["tenantId"]) == tenant
            and bool(data["menus"])
        )
    rows = [x["record"] for x in data["items"]]
    return [
        [r["id"], r["avatar"]["refId"], r["avatar"]["version"], r["displayName"]]
        for r in rows
    ] == expected[:50]


def write_receipts(seq, count, receipts):
    ids = []
    for i in range(count):
        values = receipts.get(i, [])
        require(
            len(values) == 1
            and re.fullmatch("[0-9a-f]{32}", values[0])
            and values[0] != "0" * 32,
            "入口序号缺失、重复或未覆盖",
        )
        ids.append(values[0])
    # 只允许写入实验目录。关联后删除，正式采样和原始记录格式保持不变。
    with Path(f"/out/chain-{seq}.ids").open("x") as output:
        print(*ids, sep="\n", file=output)


async def early_wake(due):
    """仅限隔离低频定时器实验。最后 8 ms 持续让出事件循环，到原计划时间才允许发送。"""
    await wait_until((due - 8_000_000) / 1e9)
    while time.monotonic_ns() < due:
        await asyncio.sleep(0)


async def window(seq, spec, ctx, inputs, start_ns=None, *, pinned=False):
    headers, expected, tenant = inputs
    # 仅隔离诊断进程开启。给入口送一个固定伪值，用返回的入口序号检查是否覆盖。
    chain = os.environ.get("FC3_CHAIN") == "1"
    receipts = {}
    if chain:
        headers = {**headers, "X-Fc-Lab-Seq": "0" * 32}
    trace = aiohttp.TraceConfig()

    async def queued(session, context, params):
        context.trace_request_ctx["queue"] = time.monotonic_ns()

    async def ready(session, context, params):
        timing = context.trace_request_ctx
        timing["wait"] = time.monotonic_ns() - timing["queue"]

    trace.on_connection_queued_start.append(queued)
    trace.on_connection_queued_end.append(ready)
    async with aiohttp.ClientSession(
        headers=headers,
        connector=aiohttp.TCPConnector(ssl=ctx, limit=128),
        cookie_jar=aiohttp.DummyCookieJar(),
        trace_configs=[trace],
        timeout=aiohttp.ClientTimeout(total=10),
    ) as client:
        start = start_ns if start_ns is not None else time.monotonic_ns() + 200_000_000

        async def probe(i, due):
            key = i % 2
            timing = {}
            status, valid = 0, False
            sent = first = read = time.monotonic_ns()
            try:
                async with client.get(
                    API + PATHS[key], allow_redirects=False, trace_request_ctx=timing
                ) as r:
                    status = r.status
                    first = time.monotonic_ns()
                    body = await r.read()
                    read = time.monotonic_ns()
                    if chain:
                        receipts[i] = r.headers.getall("X-Fc-Lab-Seq", [])
                    valid = (
                        status == 200
                        and r.version == aiohttp.HttpVersion11
                        and check(body, key, expected, tenant)
                    )
            except (TimeoutError, aiohttp.ClientError, ValueError, TypeError, KeyError):
                # 失败发生在采集器也保留该计划序号，禁止记录响应或头。
                valid = False
            done = time.monotonic_ns()
            return [
                i,
                key,
                status,
                int(valid),
                sent - due,
                timing.get("wait", 0),
                first - sent,
                read - sent,
                done - due,
            ]

        jobs = []
        timer_test = spec.mode in ("wake-normal", "wake-early")
        if timer_test:
            require(pinned and spec.rate == 2 and spec.seconds == 60 and not spec.linked, "唤醒对照仅限分区低频窗")
            cpu = time.process_time_ns()
        for i in range(2 * spec.rate * spec.seconds):
            due = start + round(i * 1e9 / (2 * spec.rate))
            if spec.mode == "wake-early":
                await early_wake(due)
            elif pinned:
                await wait_until(due / 1e9)
            else:
                delay = (due - time.monotonic_ns()) / 1e9
                if delay > 0:
                    await asyncio.sleep(delay)
            jobs.append(asyncio.create_task(probe(i, due)))
        rows = await asyncio.gather(*jobs)
        if chain:
            await asyncio.to_thread(write_receipts, seq, len(rows), receipts)
        return {
            "seq": seq,
            "rate": spec.rate,
            "seconds": spec.seconds,
            "observations": rows,
            **({"emitterCpuNs": time.process_time_ns() - cpu} if timer_test else {}),
        }


async def collect(folder, target):
    ctx = ssl.create_default_context(cafile=str(folder / "ca.crt"))
    inputs = materials(folder)
    with target.open("x") as f:
        for seq, spec in enumerate(stability()):
            row = await window(seq, spec, ctx, inputs)
            print(json.dumps(row, separators=(",", ":")), file=f, flush=True)
            require(
                all(record[3] == 1 for record in row["observations"]),
                "业务请求失败，保留原始窗",
            )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("fixture", type=Path)
    parser.add_argument("destination", type=Path)
    args = parser.parse_args()
    asyncio.run(collect(args.fixture, args.destination))
