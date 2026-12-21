"""本机诊断。按所选计划保存原始窗口，双专池补测与原矩阵独立判定。"""

import argparse
import asyncio
import json
import math
import multiprocessing
import ssl
import time
from pathlib import Path

import aiohttp
import direct_gates
from affinity import affinity
from direct_affinity import LOADS, check_group, layout_file, sample, validate_partition
from direct_campaign import diagnostic, single_host_sample, stability, supplemental
from direct_cold import CROSS_IAM, http_routes, metric, metric_session, snapshot
from direct_load import generate
from direct_measure import materials, window
from direct_slo import require


def worker(folder, pipe, layout):
    try:
        if layout:
            affinity(layout, "businessLoad", bind=True)
        inputs = materials(folder)
        ctx = ssl.create_default_context(cafile=str(folder / "ca.crt"))
        pipe.send("ready")
        while True:
            try:
                data = pipe.recv()
            except EOFError:
                return
            if data is None:
                return
            index, spec, start = data
            affinity(layout, "businessLoad")
            data = asyncio.run(window(index, spec, ctx, inputs, start, pinned=layout is not None))
            pipe.send((data, affinity(layout, "businessLoad")))
    finally:
        pipe.close()


def background():
    import hashlib

    block = bytes(1 << 20)
    while True:
        hashlib.sha256(block).digest()


async def counters(client, iam_file=False, auth_file=False):
    values = await snapshot(client, iam_file=iam_file, auth_file=auth_file)
    values["directory"] = await metric(client, 19623, "http.server.requests", "uri:/v1/platform/files")
    values["original"] = await metric(
        client,
        19623,
        "http.server.requests",
        "uri:/v1/platform/files/{id}/{op:preview|download}",
    )
    return values


async def server_times(client, iam_file=False, auth_file=False):
    """要求对应路由已建立计数器。只输出分类汇总值。"""

    async def read(port, path):
        url = f"https://127.0.0.1:{port}/actuator/metrics/http.server.requests"
        async with client.get(url, params={"tag": "uri:" + path}, allow_redirects=False) as response:
            require(response.status == 200, "缺少服务端时间计数器")
            stats = {m["statistic"]: m["value"] for m in (await response.json())["measurements"]}
            n, seconds = stats["COUNT"], stats["TOTAL_TIME"]
            require(
                n >= 0 and int(n) == n and math.isfinite(seconds) and seconds >= 0,
                "耗时计数器无效",
            )
            return int(n), seconds

    routes = http_routes(iam_file, auth_file)
    return dict(
        zip(
            routes,
            await asyncio.gather(*(read(*pair) for pair in routes.values())),
            strict=True,
        )
    )


def server_delta(before, after, counts, *, auth_file=False):
    require(
        set(before) == set(after) == set(http_routes(False, auth_file)),
        "服务端计数覆盖不全",
    )
    delta = {}
    for key, (n, total) in after.items():
        calls = n - before[key][0]
        elapsed = (total - before[key][1]) * 1000
        require(
            calls == counts[key]
            and calls >= 0
            and math.isfinite(elapsed)
            and elapsed >= 0
            and (calls > 0) == (elapsed > 0),
            "服务端计数重置或两次采样不一致 " + key,
        )
        delta[key] = [calls, elapsed]
    return delta


async def run(
    folder,
    out,
    plan,
    pipe,
    http,
    layout,
    progress,
    gates=False,
    iam_file=False,
    auth_file=False,
    guard=None,
):
    ctx = ssl.create_default_context(cafile=str(folder / "ca.crt"))
    async with metric_session(ctx, partitioned=layout is not None) as client:
        require(pipe.poll(15) and pipe.recv() == "ready", "业务采集器未启动")
        previous = None
        for i, spec in enumerate(plan):
            if gates:
                gate_start = await direct_gates.snapshot(client, iam_file=iam_file, auth_file=auth_file)
            before = await counters(client, iam_file, auth_file)
            if http:
                times = await server_times(client, iam_file, auth_file)
            if layout:
                first = sample(layout, progress)
            guarded = guard is not None and spec.mode in ("readiness", "warm")
            if guarded:
                state = await guard.before(client, gate_start, before, first)
            start = time.monotonic_ns() + 7_000_000_000
            wall = time.time() + (start - time.monotonic_ns()) / 1e9
            pipe.send((i, spec, start))
            files = await generate(folder, spec, start, pinned=layout is not None)
            require(pipe.poll(30), "业务采集器未返回")
            row, actual = pipe.recv()
            after = await counters(client, iam_file, auth_file)
            delta = {key: after[key] - before[key] for key in after}
            row.update(scenario=spec.mode, linked=spec.linked, counters=delta, **files)
            if auth_file:
                row["authFile"] = True
                try:
                    direct_gates.check_auth_split(delta)
                except ValueError:
                    row["errors"]["cross-auth"] = 1
            if iam_file:
                row["iamFile"] = True
                if any(delta[k] != 0 for k in CROSS_IAM):
                    row["errors"]["cross-iam"] = 1
            if layout:
                try:
                    row.update(
                        window=[wall, wall + spec.seconds],
                        profile={"topology": layout, "fileBackground": False},
                        affinity={
                            "businessLoad": actual,
                            "fileLoad": affinity(layout, "fileLoad"),
                        },
                        background=[first, sample(layout, progress)],
                    )
                    previous = validate_partition(row, layout, previous)
                except (ValueError, RuntimeError, OSError, KeyError):
                    row["errors"]["partition"] = 1
            if http:
                try:
                    row["serverMs"] = server_delta(
                        times,
                        await server_times(client, iam_file, auth_file),
                        delta,
                        auth_file=auth_file,
                    )
                except (ValueError, KeyError, TimeoutError, aiohttp.ClientError):
                    row["errors"]["server-sample"] = 1
            if gates:
                try:
                    row["receiverGates"] = [
                        gate_start,
                        await direct_gates.snapshot(client, iam_file=iam_file, auth_file=auth_file),
                    ]
                    direct_gates.verify_gates(row["receiverGates"], delta)
                except (ValueError, KeyError, TimeoutError, aiohttp.ClientError):
                    row["errors"]["receiver-gates"] = 1
            try:
                if guarded:
                    row["continuity"] = state
                    await guard.finish(client, row)
            finally:
                # 预热未通过也保留原始样本，禁止拼接下一个压力窗。
                print(json.dumps(row, separators=(",", ":")), file=out, flush=True)
            print(
                i,
                spec.mode,
                sum(s[3] for s in row["observations"]),
                files["errors"],
                round(files["downloadMiBps"], 3),
                delta["session"],
                delta["authorityTotal"],
                flush=True,
            )
            # 健康测量中出现错误时保留现场和全部失败，不自动跳过该窗继续拼接。
            require(
                not files["errors"] and all(s[3] for s in row["observations"]),
                "采样有错误",
            )


def pilot(
    folder,
    target,
    plan,
    *,
    http=False,
    layout=None,
    progress=None,
    gates=False,
    iam_file=False,
    auth_file=False,
    guard=None,
):
    require(
        guard is None or (http and gates and layout and auth_file is iam_file is guard.split),
        "就绪检查要求匹配部署档及独立分区",
    )
    require(not auth_file or iam_file, "Auth 专池诊断需同时启用 IAM 专池")
    require(
        not iam_file or (layout and gates and http),
        "IAM 专池需要分区、准入及 HTTP 采集",
    )
    require((layout is None) == (progress is None), "分区和独立背景采样须同时提供")
    if layout is not None:
        check_group(layout, LOADS)
        affinity(layout, "fileLoad", bind=True)
        sample(layout, progress)
    context = multiprocessing.get_context("spawn")
    parent, child = context.Pipe()
    client = context.Process(target=worker, args=(folder, child, layout))
    pressure = None if layout else context.Process(target=background)
    with target.open("x") as out:
        if pressure:
            pressure.start()
        client.start()
        child.close()
        try:
            asyncio.run(
                run(
                    folder,
                    out,
                    plan,
                    parent,
                    http,
                    layout,
                    progress,
                    gates,
                    iam_file,
                    auth_file,
                    guard,
                )
            )
        finally:
            if pressure:
                pressure.terminate()
                pressure.join()
            parent.close()
            client.join(timeout=3)
            if client.is_alive():
                client.terminate()
                client.join()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("fixture", type=Path)
    parser.add_argument("target", type=Path)
    parser.add_argument("--linked", action="store_true")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--sample", action="store_true", help="独立三窗联动抽样，不替代完整矩阵")
    mode.add_argument("--supplemental", type=int, choices=(1, 2), help="就绪后独立执行一轮 2 RPS 正反序")
    mode.add_argument("--components", action="store_true", help="同实例预热后单独拆分四种负载")
    mode.add_argument("--recovery", action="store_true", help="单独复核三次连续短窗基线")
    mode.add_argument("--stability", action="store_true", help="预热及四组各三个业务基线")
    parser.add_argument("--layout", type=Path, help="Linux 互斥 CPU 分区清单")
    parser.add_argument("--progress", type=Path, help="独立背景进程的只读进度文件")
    parser.add_argument("--http", action="store_true", help="额外采集已预热路由的服务端耗时")
    parser.add_argument("--gates", action="store_true", help="记录三服务文件接收准入的窗前与窗后边界")
    parser.add_argument("--auth-file", action="store_true", help="Auth 专池双实例分端采集")
    parser.add_argument("--iam-file", action="store_true", help="IAM 文件专用实例与业务实例分开采集")
    parser.add_argument("--deployment", choices=("standard", "enhanced"))
    args = parser.parse_args()
    if args.deployment:
        require(args.auth_file is args.iam_file is (args.deployment == "enhanced")
                and args.layout and args.http and args.gates, "部署档、专池或采样配置不符")
    if args.sample:
        require(args.deployment and args.linked, "抽样需要显式部署和真实联动")
        plan = single_host_sample()
    elif args.supplemental:
        require(args.deployment or (args.auth_file and args.iam_file and args.gates), "补测需要完整布局")
        plan = supplemental(args.linked)[args.supplemental - 1]
    elif args.stability:
        plan = stability(args.linked)
    else:
        plan = diagnostic(args.linked, args.components, args.recovery)
    pilot(
        args.fixture,
        args.target,
        plan,
        http=args.http,
        gates=args.gates,
        iam_file=args.iam_file,
        auth_file=args.auth_file,
        layout=layout_file(args.layout) if args.layout else None,
        progress=args.progress,
    )
