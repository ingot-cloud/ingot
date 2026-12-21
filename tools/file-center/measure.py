"""P2 与 P3 单机双入口对照，仅访问隔离测试站点。见 PERFORMANCE.md。"""

import asyncio
import hashlib
import json
import math
import multiprocessing
import os
import re
import ssl
import subprocess
import sys
import time
import urllib.parse
from collections import Counter
from pathlib import Path

import aiohttp
import psutil

from affinity import affinity, pressure, validate_layout, wait_until
from avatars import member_refs, verify_batch

ports = ("auth", "iam", "bff", "gateway", "security", "member", "file")
split = os.environ.get("FC3_SPLIT") == "1"
background = os.environ.get("FC3_FILE_BACKGROUND") == "1"
if background and (sys.platform != "darwin" or not split):
    raise ValueError("文件后台调度仅用于 macOS 双进程夹具")
processes = multiprocessing.get_context("forkserver" if background else "spawn")
metrics_port = 19720 if split and os.environ.get("FC3_NATIVE") == "1" else 19520
if split:
    ports += ("fileAuth", "fileIam", "fileGateway")
x = Path(os.environ["FC2_DIR"])
if x.stat().st_mode & 0o077 or (x / "tenant-client.json").stat().st_mode & 0o077:
    raise PermissionError("临时目录及身份文件必须仅当前用户可读")
avatar_path = x / "avatars.json"
if avatar_path.stat().st_mode & 0o077:
    raise PermissionError("合成头像映射必须仅当前用户可读")
campaign = json.loads((x / "campaign.json").read_text()) if split else {}
layout = validate_layout(campaign["topology"]) if os.environ.get("FC3_PIN") == "1" else None
if layout and (not split or background or sys.platform != "linux" or not hasattr(os, "timerfd_create")
               or campaign["clock"] != "CLOCK_MONOTONIC timerfd" or campaign["authHeapMiB"] <= 0):
    raise ValueError("绑定 CPU 需要 Linux、Python 3.13+、timerfd 和 Auth 堆预算")
if __name__ == "__main__":
    affinity(layout, "fileLoad", bind=True)
expected_avatars = json.loads(avatar_path.read_text())
by_ref = {v["refId"]: v for v in expected_avatars.values()}
if len(by_ref) != len(expected_avatars):
    raise ValueError("夹具中存在重复引用")
state = json.loads((x / "tenant-client.json").read_text())
origin = state["origin"]
if origin not in ("https://tenant.localhost:19504", "https://127.0.0.1:19504"):
    raise ValueError("仅限本机租户入口")
headers = {
    "user-agent": "IngotFc2/1.0",
    "Origin": origin,
    "Referer": origin + "/",
    "Host": urllib.parse.urlparse(origin).netloc,
    "Cookie": "; ".join(state["cookies"].values()),
    "In-Ca-Sig": state["sig"],
    "In-Bff-Context-Version": str(state["version"]),
}
base = "https://127.0.0.1:19504/api/"
ctx = ssl.create_default_context(cafile=str(x / "certs/ca.crt"))


management = os.environ.get("FC3_MANAGEMENT") == "1"
public_path = os.environ.get("FC3_PUBLIC_IMAGE")
if public_path and (not management or not re.fullmatch(r"/files/v1/public/[a-f0-9-]{36}/[1-9][0-9]{0,18}", public_path)):
    raise ValueError("只允许本机平台发布的测试图片")
download_base = base
download_headers = headers
if management:
    platform_file = x / "platform-client.json"
    if platform_file.stat().st_mode & 0o077:
        raise PermissionError("平台身份文件必须仅当前用户可读")
    platform = json.loads(platform_file.read_text())
    site = "https://127.0.0.1:19503"
    if platform["origin"] != site:
        raise ValueError("仅限本机平台入口")
    download_base = site + "/api/"
    download_headers = {
        "user-agent": headers["user-agent"],
        "Origin": site,
        "Referer": site + "/",
        "Cookie": "; ".join(platform["cookies"].values()),
        "In-Ca-Sig": platform["sig"],
    }


# 可选复现浏览器的入口分组。此项写入清单指纹，不作为身份或授权依据。
if "fetchMode" in campaign:
    if campaign["fetchMode"] != "cors" or not management:
        raise ValueError("仅双站点联验支持 cors Fetch 分组")
    for credentials in (headers, download_headers):
        credentials["Sec-Fetch-Mode"] = "cors"


def client(credentials=headers, force_close=False, trace=None):
    return aiohttp.ClientSession(
        headers=credentials,
        connector=aiohttp.TCPConnector(ssl=ctx, limit=128, force_close=force_close),
        trace_configs=[trace] if trace else [],
        cookie_jar=aiohttp.DummyCookieJar(),
        timeout=aiohttp.ClientTimeout(total=65),
    )


listing = "iam/v1/tenant/members?page=1&pageSize=50"
boot = "iam/v1/me/bootstrap"
batch = "file/v1/thumbnails/batch"


async def metric(c, port, metric, tag=""):
    async with c.get(
        f"http://127.0.0.1:{metrics_port + port}/actuator/metrics/" + metric, params={"tag": tag} if tag else {}
    ) as r:
        if r.status == 404 and not metric.startswith("ingot.file.thumbnail."):
            if split and tag:
                # 没有对应标签只在已确认该实例确实暴露计数器时表示零。
                async with c.get(f"http://127.0.0.1:{metrics_port + port}/actuator/metrics/" + metric) as all_tags:
                    all_tags.raise_for_status()
                    dimension, value = tag.split(":", 1)
                    labels = next(t["values"] for t in (await all_tags.json())["availableTags"]
                                  if t["tag"] == dimension)
                    if not labels or value in labels:
                        raise ValueError("指标标签不可读取")
            return 0
        r.raise_for_status()
        return (await r.json())["measurements"][0]["value"]


async def metrics(c):
    tasks = {
        k: metric(c, p, "http.server.requests", "uri:" + route)
        for k, p, route in [
            ("auth", 0, "/inner/session-authority/access"),
            ("bffCommand", 0, "/inner/session-authority/bff-command"),
            ("iam", 8 if split else 1, "/inner/file/v1/access/batch"),
            ("check", 6, "/inner/file/v1/transfer-checks"),
            ("transfer", 6, "/inner/file/v1/transfers/{token}"),
        ]
    }
    tasks.update(
        {
            k: metric(c, 3, "spring.cloud.gateway.requests", "routeId:" + k)
            for k in ["fc1-file", "in-service-iam"]
        }
    )
    tasks.update(
        {
            k: metric(c, 6, "ingot.file.thumbnail." + k)
            for k in ["gets", "hits", "failures", "original.gets", "generated", "generation.failures", "active", "queued", "inflight", "cached"]
        }
    )
    if split:
        tasks.update({
            "fileAuth": metric(c, 7, "http.server.requests", "uri:/inner/session-authority/access"),
            "fileBff": metric(c, 7, "http.server.requests", "uri:/inner/session-authority/bff-command"),
            "fileGateway": metric(c, 9, "spring.cloud.gateway.requests", "routeId:fc1-file"),
            "mainIamBatch": metric(c, 1, "http.server.requests", "uri:/inner/file/v1/access/batch"),
        })
    return Counter(dict(zip(tasks, await asyncio.gather(*tasks.values()))))


now = time.monotonic
MiB = 1024**2


async def fixtures(task):
    if not re.fullmatch(r"[0-9a-f-]{36}" if management else r"[1-9][0-9]{0,18}", task):
        raise ValueError("任务号无效")
    async with client() as c, client(download_headers) as dc:

        async def get(url):
            async with c.get(base + url, allow_redirects=False) as response:
                if response.status != 200:
                    raise ValueError("未取得测试资源")
                obj = await response.json()
                if obj["code"] != "S0200":
                    raise ValueError("业务查询失败")
                return obj["data"]

        data = await get(listing)
        refs = member_refs(data["items"], expected_avatars)
        if len(refs) != 50 or len(set(refs)) != 50:
            raise ValueError("需要 50 个不同头像")
        if management:
            root = "file/v1/platform/files/" + task
            async with dc.get(download_base + root + "/references", allow_redirects=False) as response:
                response.raise_for_status()
                links = (await response.json())["data"]
                if int(links["total"]) != 1:
                    raise ValueError("需要单个可下载的平台自有文件引用")
                ref = links["items"][0]["refId"]
        else:
            result = await get("iam/v1/tenant/downloads/" + task)
            if result["downloadAvailability"] != "AVAILABLE":
                raise ValueError("需要可下载的任务")
            ref = result["fileRef"]["refId"]
        if not re.fullmatch(r"[a-zA-Z0-9_-]{1,36}", ref):
            raise ValueError("无效下载引用")
        path = root + "/download?refId=" + ref if management else "file/v1/references/" + ref + "/download"
        async with dc.head(download_base + path, allow_redirects=False) as response:
            if response.status != 200 or response.content_length != length:
                raise ValueError("HEAD 授权或文件长度校验失败")
        async with dc.head(download_base + path, headers={"Cookie": ""}, allow_redirects=False) as response:
            if response.status not in (401, 403):
                raise ValueError("未登录的 HEAD 未按预期拒绝")
        return refs, path


blob = x / ("synthetic.pdf" if management else "synthetic.xlsx")
length = blob.stat().st_size
with blob.open("rb") as f:
    sha = hashlib.file_digest(f, "sha256").digest()


def summarize(vals):
    vals = sorted(vals)
    return [round(vals[math.ceil(len(vals) * q) - 1], 6) for q in [0.5, 0.95, 0.99, 1]] if vals else []


def record(sample):
    with (x / (sys.argv[1] + ".jsonl")).open("a") as f:
        f.write(json.dumps(sample) + "\n")
    print(
        sample["scenario"],
        sample["duration"],
        sample["results"],
        sample["traffic"],
        sample["errors"],
        flush=True,
    )


def network():
    """仅在指定隔离实验容器时取 eth0 双向字节，不采集其他项目流量。"""
    prefix = os.environ.get("FC2_CONTAINERS")
    if not prefix:
        return Counter()
    if not re.fullmatch(r"ingot-verify-[a-f0-9]{10}", prefix):
        raise ValueError("仅限本机临时验证容器")
    totals = Counter()
    for service in ("edge", "minio"):
        raw = subprocess.check_output(
            ["docker", "exec", prefix + "-" + service, "cat", "/proc/net/dev"], text=True, timeout=5
        )
        row = next(line.split() for line in raw.splitlines() if line.strip().startswith("eth0:"))
        totals[service + "Rx"] = int(row[1])
        totals[service + "Tx"] = int(row[9])
    return totals


async def avatar_groups(c, refs):
    pages = int(os.environ.get("FC2_AVATAR_PAGES", "1"))
    if not 1 <= pages <= 4:
        raise ValueError("头像页数须为 1 到 4")
    groups = [refs]
    for page in range(2, pages + 1):
        url = listing.replace("page=1", f"page={page}")
        async with c.get(base + url, allow_redirects=False) as response:
            body = await response.json()
            if response.status != 200 or body["code"] != "S0200":
                raise ValueError("未取得轮换成员")
            groups.append(member_refs(body["data"]["items"], expected_avatars))
    if any(len(group) != 50 for group in groups) or len(set().union(*groups)) != 50 * pages:
        raise ValueError("每页需有 50 个有效头像，跨页不能重复")
    return groups


async def timings(c):
    # 记录累计计时器的差分，不能将服务端均值当作客户端分位值。
    values = {}
    for key, port, route in (("members", 1, "/v1/tenant/members"),
                             ("bootstrap", 1, "/v1/me/bootstrap"),
                             ("authority", 0, "/inner/session-authority/access")):
        async with c.get(f"http://127.0.0.1:{metrics_port+port}/actuator/metrics/http.server.requests",
                         params={"tag": "uri:" + route}) as response:
            if response.status == 404:
                # 首次访问前没有此标签。结束时按实发请求数核对，持续缺失不得通过。
                values[key] = [0, 0]
                continue
            response.raise_for_status()
            values[key] = [m["value"] for m in (await response.json())["measurements"][:2]]
    if layout:
        for name in ("auth", "iam", "file", "fileAuth", "fileIam"):
            port = metrics_port + ports.index(name)
            async with c.get(f"http://127.0.0.1:{port}/actuator/metrics/jvm.gc.pause") as response:
                response.raise_for_status()
                samples = {m["statistic"]: m["value"] for m in (await response.json())["measurements"]}
                values[name + "Gc"] = [samples["COUNT"], samples["TOTAL_TIME"]]
    return values


async def container_sample(c, port):
    heap, threads, usage, cores = await asyncio.gather(
        metric(c, port, "jvm.memory.used", "area:heap"), metric(c, port, "jvm.threads.live"),
        metric(c, port, "process.cpu.usage"), metric(c, port, "system.cpu.count"))
    if min(heap, threads, cores) <= 0:
        raise RuntimeError("缺少隔离实例指标")
    return [round(heap / MiB, 2), threads, round(usage * cores * 100, 2)]


BUSINESS = ("members", "bootstrap")


def worker(pipe, name, duration, rps, refs):
    """业务客户端拥有独立事件循环和连接池，不承担文件传输和采样。"""
    try:
        affinity(layout, "businessLoad", bind=True)
        asyncio.run(run(name, duration, rps, refs, None, 0, False, pipe))
    finally:
        pipe.close()


def observations():
    # 隔离入口和业务 IAM 只输出路由及耗时，禁记查询串、Cookie 和头。
    return {k: (x / (k + ".times")).open() for k in ("gateway", "iam")}


def server_times(logs):
    values = {}
    for service, log in logs.items():
        times = {k: [] for k in BUSINESS}
        for line in log:
            route, duration = line.split()
            for key, suffix in zip(BUSINESS, ("/v1/tenant/members", "/v1/me/bootstrap")):
                if route.endswith(suffix):
                    times[key].append(float(duration) * (1000 if service == "gateway" else 0.001))
        log.close()
        values[service] = {k: {"count": len(v), "ms": summarize(v)} for k, v in times.items()}
    return values


def profile():
    manifest = json.loads((x / "campaign.json").read_text())
    if (manifest["driver"] not in ("MINIO", "RUSTFS") or manifest["cache"] not in ("hot", "low")
            or manifest["fileDatabase"] != "dedicated" or manifest["pool"] != "isolated"
            or manifest["connection"] != "keepalive" or not all(manifest[k] for k in
                ("JDK", "server", "cpu", "topology", "cacheMiB", "tenantId"))):
        raise ValueError("测试拓扑或环境元数据不完整")
    return {"driver": manifest["driver"], "cache": manifest["cache"], "fileBackground": background,
            **({"fetchMode": manifest["fetchMode"]} if "fetchMode" in manifest else {}),
            **({"topology": layout, "authHeapMiB": manifest["authHeapMiB"],
                "clock": manifest["clock"]} if layout else {}),
            "fingerprint": hashlib.sha256(json.dumps(manifest, sort_keys=True).encode()
                                          + avatar_path.read_bytes() + sha
                                          + (x / "public.png").read_bytes() + public_path.encode()
                                          + (x / "directory.json").read_bytes()
                                          + (x / "tenant-client.json").read_bytes()
                                          + (x / "platform-client.json").read_bytes()).hexdigest()}


frozen = profile() if split else None


async def run(name, duration, rps, refs, path, speed, staggered, pipe=None):
    photos = name in ["photos", "pair", "mix", "warm"]
    large = name in ["large", "pair", "mix", "warm"]
    procs = {} if split else {s: psutil.Process(int((x / (s + ".pid")).read_text())) for s in ports}
    for p in procs.values():
        p.cpu_percent()
    vals = {k: [] for k in ["members", "bootstrap", "photos", "download"]}
    if name in ("directory", "shift", "public") and not public_path:
        raise ValueError("单项治理测试必须配置平台与匿名图片")
    if public_path and name in ("warm", "mix", "directory", "shift"):
        vals["directory"] = []
    if public_path and name in ("warm", "mix", "public"):
        vals["public"] = []
        expected_public = hashlib.sha256((x / "public.png").read_bytes()).digest()
    results = {k: Counter() for k in vals}
    errors = Counter()
    stopped = asyncio.Event()
    elapsed = duration
    traffic = Counter()
    tasks = set()
    resources = []
    # 记录排队和实际完整传输，避免通过丢弃下载来降低普通业务延迟。
    first_bytes = []
    active = set()
    verified = [0] * 5
    stages = {k: {s: [] for s in ("dispatch", "headers", "read", "verify")} for k in vals}
    connections = Counter()
    trace = aiohttp.TraceConfig()

    async def opened(*args):
        connections["opened"] += 1

    async def reused(*args):
        connections["reused"] += 1

    trace.on_connection_create_start.append(opened)
    trace.on_connection_reuseconn.append(reused)
    async with client() as c, client(download_headers) as dc, client({}) as anonymous, aiohttp.ClientSession() as mc, client(headers, name=="fresh", trace) as business:
        actual = {k: [] for k in BUSINESS}
        if pipe is not None:
            pipe.send(("ready", affinity(layout, "businessLoad")))
            start = pipe.recv()
        else:
            groups = await avatar_groups(c, refs) if photos else []
            directory = json.loads((x / "directory.json").read_text()) if management and split else None
            if split:
                affinity(layout, "fileLoad")
                parent, child = processes.Pipe()
                proc = processes.Process(
                    target=worker, args=(child, name, duration, rps, refs), daemon=True)
                proc.start()
                child.close()
                if not parent.poll(20) or parent.recv() != ("ready", layout and sorted(layout["businessLoad"])):
                    raise RuntimeError("业务进程未就绪")
                if background:
                    # 首个业务进程已从常规优先级的 forkserver 创建，后续各窗沿用该服务器。
                    # 只调整执行文件流量及采样的父进程，不改变业务请求的计时或频率。
                    subprocess.run(["taskpolicy", "-b", "-p", str(os.getpid())], check=True)
                logs = observations()
                for log in logs.values():
                    log.seek(0, 2)

            before = network()
            first = await metrics(mc)
            timers = await timings(mc)
            # 错峰时提前拉起前四路，避免把爬坡期混入稳态吞吐。
            offset = length / (speed * MiB * 5) if large and staggered else 0
            start = now() + 0.1 + 4 * offset
            if split:
                parent.send(start)
        end = start + duration
        wall = time.time() + start - now()

        async def query(key, url, expected, n):
            try:
                sent = now()
                session, target = (c if key == "photos" else business), base + url
                if key == "directory":
                    session, target = dc, download_base + url
                elif key == "public":
                    session, target = anonymous, site + url
                async with session.request(
                    "POST" if key == "photos" else "GET",
                    target,
                    json={"refIds": groups[n % len(groups)], "size": "SMALL"} if key == "photos" else None,
                    allow_redirects=False,
                ) as r:
                    received = now()
                    results[key][str(r.status)] += 1
                    data = await r.read()
                    read = now()
                    if key in BUSINESS:
                        actual[key].append((read - sent) * 1000)
                    traffic[key] += len(data)
                    if r.status != 200:
                        errors[key + "-" + str(r.status)] += 1
                    elif key == "public":
                        if hashlib.sha256(data).digest() != expected_public:
                            errors["public-digest"] += 1
                    elif key == "photos":
                        verify_batch(r.headers["Content-Type"], data, groups[n % len(groups)], by_ref)
                    else:
                        j = json.loads(data)
                        if j["code"] != "S0200":
                            errors[key + "-code"] += 1
                        elif (
                            key == "members"
                            and member_refs(j["data"]["items"], expected_avatars) != refs
                        ):
                            errors["members-list"] += 1
                        elif key == "directory" and split and j["data"] != directory:
                            errors["directory-content"] += 1
                        elif key == "bootstrap" and (j["data"]["context"]["domain"] != "TENANT"
                                or split and str(j["data"]["context"]["tenantId"]) != str(campaign["tenantId"])):
                            errors["bootstrap-domain"] += 1
                    for part, dt in zip(stages[key].values(), (sent-expected, received-sent, read-received, now()-read)):
                        part.append(dt * 1000)
            except (aiohttp.ClientError, TimeoutError, ValueError, KeyError, TypeError) as e:
                errors[key + "-" + type(e).__name__] += 1
            vals[key].append((now() - expected) * 1000)

        # 到达时间固定。把排队也计入延迟，避免慢响应减少实际施压。
        async def schedule(key, url, rate, offset):
            for n in range(duration * rate):
                expected = start + n / rate + offset
                if layout:
                    await wait_until(expected)
                else:
                    await asyncio.sleep(max(0, expected - now()))
                if stopped.is_set():
                    return
                if len(tasks) > 100:
                    errors["overrun"] += 1
                    continue
                task = asyncio.create_task(query(key, url, expected, n))
                tasks.add(task)
                task.add_done_callback(tasks.discard)

        # 不缓存正文，时间窗结束后允许已开始的下载校验至 EOF。
        async def stream(slot):
            await asyncio.sleep(max(0, start - slot * offset - now()))
            while now() < end and not stopped.is_set():
                t = now()
                h = hashlib.sha256()
                size = 0
                try:
                    async with dc.get(download_base + path, allow_redirects=False) as r:
                        results["download"][str(r.status)] += 1
                        if r.status != 200:
                            errors["download-" + str(r.status)] += 1
                            await asyncio.sleep(1)
                            continue
                        async for chunk in r.content.iter_chunked(262144):
                            if not size:
                                first_bytes.append((now() - t) * 1000)
                                active.add(slot)
                            size += len(chunk)
                            if start <= now() < end:
                                traffic["download"] += len(chunk)
                            h.update(chunk)
                            await asyncio.sleep(max(0, t + size / (speed * MiB) - now()))
                        if size != length or h.digest() != sha:
                            errors["digest"] += 1
                        else:
                            verified[slot] += 1
                            vals["download"].append((now() - t) * 1000)
                except (aiohttp.ClientError, TimeoutError, ValueError, KeyError, TypeError) as e:
                    errors["download-" + type(e).__name__] += 1
                    await asyncio.sleep(1)
                finally:
                    active.discard(slot)

        async def monitor():
            nonlocal elapsed
            await asyncio.sleep(max(0, start - now()))
            for proc in procs.values():
                proc.cpu_percent()
            while now() < end:
                await asyncio.sleep(1)
                d = {"second": round(now() - start, 2), "streaming": len(active)}
                if layout:
                    d.update(pressure())
                if split:
                    d.update(zip(ports, await asyncio.gather(*(container_sample(mc, i) for i in range(len(ports))))))
                for s, p in procs.items():
                    d[s] = [round(p.memory_info().rss / MiB, 2), p.num_threads(), p.cpu_percent()]
                for k in ["active", "queued", "inflight", "cached"]:
                    d[k] = await metric(mc, 6, "ingot.file.thumbnail." + k)
                d["gcCount"] = await metric(mc, 6, "jvm.gc.pause")
                d["heap"] = await metric(mc, 6, "jvm.memory.used", "area:heap")
                d["weight"] = await metric(mc, 6, "ingot.file.thumbnail.weight")
                d["reserved"] = await metric(mc, 6, "ingot.file.thumbnail.reserved")
                resources.append(d)
                if len(resources) % 15 == 0:
                    print(
                        name,
                        len(resources),
                        {k: summarize(v)[:2] for k, v in vals.items()},
                        dict(errors),
                        flush=True,
                    )
                if sum(errors.values()) > 100:
                    # 不再施压，保留失败现场，等待已发送请求收尾后再关闭连接池。
                    elapsed = min(duration, now() - start)
                    stopped.set()
                    return

        jobs = []
        if not split or pipe is not None:
            jobs.extend([schedule("members", listing, rps, 0), schedule("bootstrap", boot, rps, 0.5 / rps)])
        if pipe is not None:
            await asyncio.gather(*jobs)
            if tasks:
                await asyncio.gather(*tasks)
            pipe.send((vals, actual, results, stages, traffic, errors, connections, affinity(layout, "businessLoad")))
            return
        jobs.append(monitor())
        if "directory" in vals:
            jobs.append(schedule("directory", "file/v1/platform/files?pageSize=50", 2, 0.325 if name == "shift" else 0.075))
        if "public" in vals:
            jobs.append(schedule("public", public_path, 5, 0.09))
        if photos:
            jobs.append(schedule("photos", batch, 10, 0.025))
        if large:
            jobs.extend(stream(i) for i in range(5))
        await asyncio.gather(*jobs)
        if tasks:
            await asyncio.gather(*tasks)
        if split:
            if not parent.poll(70):
                proc.terminate()
                proc.join()
                raise RuntimeError("业务进程超时")
            v, actual, counts, parts, totals, failures, connections, business_cpus = parent.recv()
            parent.close()
            proc.join(5)
            if proc.exitcode != 0:
                raise RuntimeError("业务进程异常退出")
            for k in BUSINESS:
                vals[k], results[k], stages[k] = v[k], counts[k], parts[k]
            traffic.update(totals)
            errors.update(failures)
        final_timers = await timings(mc)
        last = await metrics(mc)
        gauges = {"active", "queued", "inflight", "cached"}
        if any(last[k] < first[k] for k in first.keys() - gauges):
            raise ValueError("调用计数器发生重置")
        diff = Counter({k: last[k] - first[k] for k in first.keys() - gauges})
        for k in ("gets", "hits", "failures", "original.gets", "generation.failures", "generated"):
            diff[k] = last[k] - first[k]
        after = network()
        if any(after[k] < value for k, value in before.items()):
            raise ValueError("网络计数器发生重置")
        if split and profile() != frozen:
            errors["fixture-changed"] += 1
        record(
            {
                "scenario": name,
                "profile": frozen,
                **({"affinity": {"businessLoad": business_cpus,
                                 "fileLoad": affinity(layout, "fileLoad")}} if layout else {}),
                "serviceTimes": server_times(logs) if split else {},
                "actualMs": {k: summarize(v) for k, v in actual.items()},
                "actualCount": {k: len(v) for k, v in actual.items()},
                "sampling": "actuator-heap-liveThreads-cpu" if split else "psutil-rss-threads-cpu",
                "window": [wall, wall + elapsed],
                "stoppedEarly": stopped.is_set(),
                "elapsed": elapsed,
                "connections": connections,
                "stagesMs": {k: {s: summarize(v) for s, v in d.items()} for k, d in stages.items() if d["headers"]},
                "server": {k: {"count": n-timers[k][0], "totalMs": round(1000*(seconds-timers[k][1]), 2)}
                           for k, (n, seconds) in final_timers.items()},
                "networkBytes": {k: after[k] - value for k, value in before.items()},
                "avatarPages": len(groups),
                "fileBytesPeak": {k: max(d[k] for d in resources) for k in ("heap", "weight", "reserved")},
                "speedMiBps": speed if large else 0,
                "staggered": staggered,
                "bytesPerFile": length,
                "downloadMiBps": None if stopped.is_set() else round(traffic["download"] / MiB / duration, 3),
                "downloadFirstByteMs": summarize(first_bytes),
                "verifiedBySlot": verified,
                "streamSamples": Counter(d["streaming"] for d in resources),
                "duration": duration,
                "rps": rps,
                "results": results,
                "errors": errors,
                "traffic": traffic,
                "metrics": diff,
                "latency": {k: summarize(v) for k, v in vals.items()},
                "peaks": {s: [max(d[s][i] for d in resources) for i in range(3)] for s in ports},
                "queue": {
                    k: max(d[k] for d in resources) for k in ["active", "queued", "inflight", "cached"]
                },
                **({"pressure": {"peakRunnable": max(d["runnable"] for d in resources),
                                 "cpuWaitUs": resources[-1]["cpuWaitUs"] - resources[0]["cpuWaitUs"],
                                 "seconds": resources[-1]["second"] - resources[0]["second"],
                                 "samples": len(resources)}} if layout else {}),
                "samples": resources,
            }
        )
        if stopped.is_set():
            raise RuntimeError("错误超过 100，已停止施压并保存不完整窗口")


async def main():
    if len(sys.argv) < 4 or not re.fullmatch("[a-zA-Z0-9_-]+", sys.argv[1]):
        raise ValueError("参数应为报告名、任务号与场景")
    target = x / (sys.argv[1] + ".jsonl")
    target.touch(exist_ok=False, mode=0o600)
    refs, path = await fixtures(sys.argv[2])
    for spec in sys.argv[3:]:
        mode, sec, rps, *options = spec.split("/")
        speed = int(options[0]) if options else 8
        if speed not in [2, 4, 8] or options[1:] not in ([], ["stagger"]):
            raise ValueError("下载速率只支持 2、4、8，可追加 /stagger")
        if options and mode not in ["large", "pair", "mix", "warm"]:
            raise ValueError("无下载的场景请省略速率与错峰参数")
        if mode not in ["warm", "mix", "photos", "large", "base", "fresh", "pair", "directory", "shift", "public"] or not (
            1 <= int(sec) <= 900 and 1 <= int(rps) <= 25
        ):
            raise ValueError("非法场景")
        await run(mode, int(sec), int(rps), refs, path, speed, len(options) == 2)


if __name__ == "__main__":
    asyncio.run(main())
