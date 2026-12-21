"""对隔离直连站点执行单批冷读。要求独占窗口、单 File 和共享权威接收端。"""

import argparse
import asyncio
import json
import ssl
from pathlib import Path

import aiohttp
from avatars import verify_batch
from direct_counts import EMPTY, cold
from direct_measure import materials
from direct_slo import require

HTTP = {
    "control": (19623, "/v1/thumbnails/batch"),
    "transfer": (19623, "/inner/file/v1/transfers/{token}"),
    "batch": (19621, "/inner/file/v1/access/batch"),
    "members": (19621, "/v1/tenant/members"),
    "bootstrap": (19621, "/v1/me/bootstrap"),
    "session": (19620, "/inner/session-authority/file-session"),
    "authorityTotal": (19620, "/inner/session-authority/access"),
    "businessBff": (19620, "/inner/session-authority/bff-command"),
}


def metric_session(ctx, *, partitioned):
    # 分区实验的管理转发器监听队列很短。同一管理端口只保留一个连接。
    # 此客户端不能与业务或文件共用，否则会改变实际并发量。
    return aiohttp.ClientSession(
        connector=aiohttp.TCPConnector(ssl=ctx, limit_per_host=1 if partitioned else 0),
        cookie_jar=aiohttp.DummyCookieJar(),
        timeout=aiohttp.ClientTimeout(total=15),
    )


async def metric(client, port, name, tag=None):
    scheme = "http" if port == 19626 else "https"
    url = f"{scheme}://127.0.0.1:{port}/actuator/metrics/" + name
    async with client.get(url, params={"tag": tag} if tag else {}, allow_redirects=False) as response:
        if tag and response.status == 404:
            # 只有整个计数器存在且当前标签确实不存在时才能认定为零。
            async with client.get(url, allow_redirects=False) as index:
                require(index.status == 200, "计数器不可读取")
                dimension, value = tag.split(":", 1)
                options = [
                    t["values"] for t in (await index.json())["availableTags"] if t["tag"] == dimension
                ]
                require(
                    len(options) == 1 and options[0] and value not in options[0],
                    "计数器标签不可读取",
                )
                return 0
        require(response.status == 200, "指标不可读取")
        values = (await response.json())["measurements"]
        require(
            len(values) > 0
            and values[0]["statistic"] in ("COUNT", "VALUE")
            and values[0]["value"] >= 0
            and values[0]["value"] == int(values[0]["value"]),
            "指标类型不符",
        )
        return int(values[0]["value"])


AUTH_FILE_PORT = 19631
IAM_FILE_PORT = 19630
CROSS_IAM = ("businessBatch", "fileMembers", "fileBootstrap")


def http_routes(iam_file, auth_file=False):
    routes = HTTP.copy()
    if iam_file:
        routes["batch"] = (IAM_FILE_PORT, HTTP["batch"][1])
    if auth_file:
        routes["session"] = (AUTH_FILE_PORT, HTTP["session"][1])
        routes["fileAccess"] = (AUTH_FILE_PORT, HTTP["authorityTotal"][1])
        routes["businessAccess"] = routes.pop("authorityTotal")
    return routes


async def snapshot(client, *, iam_file=False, auth_file=False):
    calls = {
        k: metric(client, port, "http.server.requests", "uri:" + path)
        for k, (port, path) in http_routes(iam_file, auth_file).items()
    }
    if iam_file:
        for key, (port, path) in zip(
            CROSS_IAM,
            (
                HTTP["batch"],
                (IAM_FILE_PORT, HTTP["members"][1]),
                (IAM_FILE_PORT, HTTP["bootstrap"][1]),
            ),
            strict=True,
        ):
            calls[key] = metric(client, port, "http.server.requests", "uri:" + path)
    if auth_file:
        calls["businessSession"] = metric(
            client,
            HTTP["session"][0],
            "http.server.requests",
            "uri:" + HTTP["session"][1],
        )
        calls["fileBff"] = metric(
            client,
            AUTH_FILE_PORT,
            "http.server.requests",
            "uri:" + HTTP["businessBff"][1],
        )
    for key, route in (("gateway", "fc1-file"), ("businessGateway", "in-service-iam")):
        calls[key] = metric(client, 19626, "spring.cloud.gateway.requests", "routeId:" + route)
    for name in ("gets", "hits", "cached", *EMPTY):
        calls[name] = metric(client, 19623, "ingot.file.thumbnail." + name)
    counts = dict(zip(calls, await asyncio.gather(*calls.values()), strict=True))
    if auth_file:
        counts["authorityTotal"] = counts["fileAccess"] + counts["businessAccess"]
    return counts


async def probe(folder, *, page=0, require_empty=True, split=False):
    require(type(page) is int and 0 <= page < 4, "页号无效")
    headers, expected, _ = materials(folder)
    fixtures = json.loads((folder / "avatar.json").read_bytes())
    require(
        len(fixtures) == 200 and len({item["sha256"] for item in fixtures.values()}) == 200,
        "需要四页不同的预期派生图摘要",
    )
    for mid, ref, version, name in expected:
        item = fixtures[str(mid)]
        require(
            (item["refId"], item["version"], item["name"]) == (ref, version, name),
            "夹具不匹配",
        )
    refs = [x[1] for x in expected[page * 50 : page * 50 + 50]]
    ctx = ssl.create_default_context(cafile=str(folder / "ca.crt"))
    async with aiohttp.ClientSession(
        connector=aiohttp.TCPConnector(ssl=ctx),
        cookie_jar=aiohttp.DummyCookieJar(),
        timeout=aiohttp.ClientTimeout(total=10),
    ) as client:
        before = await snapshot(client, iam_file=split, auth_file=split)
        if require_empty:
            require(before["cached"] == 0, "需要空缓存实例")
        async with client.post(
            "https://127.0.0.1:19504/api/file/v1/thumbnails/batch",
            headers=dict(headers, **{"Sec-Fetch-Mode": "cors"}),
            json={"refIds": refs, "size": "SMALL"},
            allow_redirects=False,
        ) as response:
            require(
                response.status == 200 and response.version == aiohttp.HttpVersion11,
                "冷读失败",
            )
            data = await response.read()
            verify_batch(
                response.headers["Content-Type"],
                data,
                refs,
                {v["refId"]: v for v in fixtures.values()},
            )
        after = await snapshot(client, iam_file=split, auth_file=split)
    delta = {key: after[key] - before[key] for key in before}
    # 本窗只有一次文件调用；任一业务请求混入均由 cold 拒绝。
    delta.update(access=delta["authorityTotal"], bff=delta["businessBff"])
    return delta


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("fixture", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    with args.output.open("x") as out:
        result = asyncio.run(probe(args.fixture))
        print(json.dumps(result), file=out)
    cold(result)
