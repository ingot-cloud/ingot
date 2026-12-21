"""隔离回环 B 请求发生器，业务、文件分进程。只测量，不能据此单独判定准入。"""

import asyncio
import hashlib
import json
import re
import ssl
import time
from collections import Counter
from contextlib import AsyncExitStack

import aiohttp
from affinity import wait_until
from avatars import member_refs, verify_batch
from direct_measure import API, materials
from direct_slo import require

SITE = "https://127.0.0.1:19503"
PLATFORM = "https://platform.localhost:19503"
MIB = 1024**2


def load(folder):
    headers, rows, _ = materials(folder)
    ph = folder / "platform"
    require(ph.is_file() and not ph.is_symlink() and not ph.stat().st_mode & 0o077, "需要私有平台夹具")
    platform = json.loads(ph.read_text())
    require(
        set(platform) in (set(headers), set(headers) - {"in-bff-context-version"})
        and platform["origin"] == PLATFORM
        and platform["Host"] == "platform.localhost:19503"
        and platform["referer"] == PLATFORM + "/",
        "仅允许本机平台站点",
    )
    avatars = json.loads((folder / "avatar.json").read_text())
    groups = [[x[1] for x in rows[i : i + 50]] for i in range(0, 200, 50)]
    require(
        all(
            [row[1], row[2], row[3]] == [avatars[str(row[0])][k] for k in ("refId", "version", "name")]
            for row in rows
        ),
        "头像版本不符",
    )
    require(len(avatars) == len({x["sha256"] for x in avatars.values()}) == 200, "需要 200 张不同图片")
    public = (folder / "public-path").read_text().strip()
    download = (folder / "url").read_text().strip()
    require(
        re.fullmatch("/files/v1/public/[a-f0-9-]{36}/[1-9][0-9]{0,18}", public)
        and re.fullmatch(
            r"/api/file/v1/platform/files/[a-f0-9-]{36}/download\?refId=[a-f0-9-]{36}", download
        ),
        "未识别的本机测试路径",
    )
    digest = (folder / "pdf.sha256").read_text().strip()
    require(re.fullmatch("[a-f0-9]{64}", digest), "需要原件摘要")
    return (headers, platform, avatars, groups, public, download, digest)


async def sleep_until(target):
    delay = target - time.monotonic()
    if delay > 0:
        await asyncio.sleep(delay)


async def generate(folder, spec, start_ns, *, pinned=False):
    until = wait_until if pinned else sleep_until
    h, ph, avatars, groups, public, download, digest = load(folder)
    by_ref = {r["refId"]: r for r in avatars.values()}
    expected = json.loads((folder / "directory").read_text())
    png = (folder / "public.png").read_bytes()
    ctx = ssl.create_default_context(cafile=str(folder / "ca.crt"))
    start = start_ns / 1e9
    end = start + spec.seconds
    large = spec.mode in ("mix", "warm", "large", "pair")
    planned = spec.counts(int(large))
    slots = [0] * 5 if large else []
    results = {key: Counter() for key in planned if key not in ("members", "bootstrap")}
    errors = Counter()
    inflight = set()
    histogram = Counter()
    volume = 0
    busy = set()
    jobs = []
    available = {}
    timing = []
    outcomes = []
    async with AsyncExitStack() as stack:

        async def client(headers):
            return await stack.enter_async_context(
                aiohttp.ClientSession(
                    headers={**headers, "Sec-Fetch-Mode": "cors"},
                    cookie_jar=aiohttp.DummyCookieJar(),
                    connector=aiohttp.TCPConnector(limit=128, ssl=ctx),
                    timeout=aiohttp.ClientTimeout(total=30),
                )
            )

        tenant, admin, anonymous = await client(h), await client(ph), await client({"Host": ph["Host"]})

        async def request(kind, index, when):
            begin = time.monotonic()
            status, rejected_at_edge = 0, False
            page = index % 4
            try:
                if kind == "linked":
                    call = tenant.get(
                        API + f"tenant/members?page={page + 1}&pageSize=50", allow_redirects=False
                    )
                elif kind == "photos":
                    refs = available.pop(index, None) if spec.linked else groups[page]
                    if refs is None:
                        errors["list-missed"] += 1
                        return
                    call = tenant.post(
                        "https://127.0.0.1:19504/api/file/v1/thumbnails/batch",
                        json={"size": "SMALL", "refIds": refs},
                        allow_redirects=False,
                    )
                elif kind == "directory":
                    call = admin.get(SITE + "/api/file/v1/platform/files?pageSize=50", allow_redirects=False)
                else:
                    call = anonymous.get(SITE + public, allow_redirects=False)
                async with call as response:
                    status = response.status
                    # 仅本机隔离副本的限流错误页提供诊断标志，不记录头或身份。
                    rejected_at_edge = status == 429 and response.headers.get("X-Fc-Lab-Busy") == "edge"
                    results[kind][str(status)] += 1
                    body = await response.read()
                    require(response.status == 200 and response.version == aiohttp.HttpVersion11, "HTTP")
                    if kind == "photos":
                        verify_batch(response.headers["Content-Type"], body, refs, by_ref)
                    elif kind == "public":
                        require(body == png, "public")
                    else:
                        message = json.loads(body)
                        require(message["code"] == "S0200", "code")
                        if kind == "directory":
                            require(message["data"] == expected, "directory")
                        else:
                            visible = member_refs(message["data"]["items"], avatars)
                            require(visible == groups[page], "visible")
                            if planned["photos"]:
                                available[index] = visible
            except (
                aiohttp.ClientError,
                TimeoutError,
                ValueError,
                TypeError,
                KeyError,
                IndexError,
                AttributeError,
            ) as error:
                errors[kind + "-" + type(error).__name__] += 1
            finally:
                outcomes.append([kind, index, status, rejected_at_edge])
                timing.append(
                    [kind, index, round((begin - when) * 1e6), round((time.monotonic() - when) * 1e6)]
                )

        async def schedule(kind, rate, offset):
            for index in range(planned[kind]):
                when = start + index / rate + offset
                await until(when)
                if len(busy) >= 100:
                    errors["overrun"] += 1
                    continue
                task = asyncio.create_task(request(kind, index, when))
                jobs.append(task)
                busy.add(task)
                task.add_done_callback(busy.discard)

        async def stream(slot):
            nonlocal volume
            await until(start - slot * 1.6)
            while time.monotonic() < end:
                launch = time.monotonic()
                size = 0
                sha = hashlib.sha256()
                try:
                    async with admin.get(SITE + download, allow_redirects=False) as response:
                        results["download"][str(response.status)] += 1
                        require(response.status == 200 and response.version == aiohttp.HttpVersion11, "HTTP")
                        async for block in response.content.iter_chunked(262144):
                            inflight.add(slot)
                            size += len(block)
                            if start <= time.monotonic() < end:
                                volume += len(block)
                            sha.update(block)
                            await until(launch + size / (8 * MIB))
                        require(size == 64 * MIB and sha.hexdigest() == digest, "digest")
                        slots[slot] += 1
                except (aiohttp.ClientError, TimeoutError, ValueError) as error:
                    errors["download-" + type(error).__name__] += 1
                    await asyncio.sleep(1)
                finally:
                    inflight.discard(slot)

        async def sample():
            for sec in range(spec.seconds):
                await until(start + sec + 0.5)
                histogram[str(len(inflight))] += 1

        timers = [
            schedule("directory", spec.directories if spec.mode == "readiness" else 2, 0.075),
            schedule("public", 5, 0.09),
            schedule("linked", 10, 0),
            schedule("photos", spec.batches if spec.mode == "readiness" else 10, 0.095 if spec.linked else 0.025),
            sample(),
        ]
        await asyncio.gather(*timers, *(stream(i) for i in range(len(slots))))
        await asyncio.gather(*jobs)
        if available:
            errors["unconsumed"] += len(available)
        return {
            "errors": dict(errors),
            "results": results,
            "verifiedBySlot": slots,
            "streamSamples": histogram,
            "bytesPerFile": 64 * MIB,
            "speedMiBps": 8,
            "staggered": True,
            "downloadMiBps": volume / MIB / spec.seconds,
            "timingUs": sorted(timing),
            "outcomes": sorted(outcomes),
        }
