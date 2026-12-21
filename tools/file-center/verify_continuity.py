"""在预先隔离的 P3 环境验证文件故障时的业务可用性。本脚本不启停服务。"""

import argparse
import asyncio
import json
import re
import time

import measure as m
from verify_limits import check


async def business(client):
    for route in (m.boot, m.listing):
        async with client.get(m.base + route, allow_redirects=False) as response:
            check(response.status == 200, "业务请求失败")
            result = await response.json()
            check(result["code"] == "S0200", "业务返回错误")
            data = result["data"]
            if route == m.boot:
                ctx = data["context"]
                check(ctx["domain"] == "TENANT" and str(ctx["tenantId"]) == str(m.campaign["tenantId"]), "租户错误")
            else:
                refs = m.member_refs(data["items"], m.expected_avatars)
                check(len(refs) == len(set(refs)) == 50, "需要 50 个不同的头像")
                return refs


async def unavailable(response):
    check(response.status == 503 and response.content_type == "application/json", "故障响应未统一")
    check((await response.json())["code"] == "FileUnavailable", "文件错误码错误")
    check(b"minio" not in (await response.read()).lower() and "Location" not in response.headers,
          "错误响应泄露存储信息或重定向")


async def main(case):
    check(m.management and m.split, "需要独立实例池与双身份")
    async with m.client() as tenant, m.client(m.download_headers) as platform, m.aiohttp.ClientSession() as metrics:
        async def fallback_count():
            return await m.metric(metrics, 3, "spring.cloud.gateway.requests", "routeId:fc1-file")

        before = await fallback_count()
        refs = await business(tenant)
        start = time.time()
        started = time.monotonic()
        if case == "storage":
            # 此时存储不可达，不能调用包含成功 HEAD 断言的 fixtures。
            task = (m.x / "download").read_text().strip()
            check(re.fullmatch(r"[0-9a-f-]{36}", task), "需要本机测试文件")
            root = m.download_base + "file/v1/platform/files/" + task
            async with platform.get(root + "/references", allow_redirects=False) as response:
                result = await response.json()
                check(response.status == 200 and result["code"] == "S0200", "查询自有引用失败")
                refs_page = result["data"]
                check(int(refs_page["total"]) == 1, "需要单个测试引用")
                ref = refs_page["items"][0]["refId"]
            return_request = platform.get(root + "/download", params={"refId": ref},
                                          headers={"Range": "bytes=0-1023"}, allow_redirects=False)
        else:
            return_request = tenant.post(m.base + m.batch, json={"refIds": refs, "size": "SMALL"},
                                         allow_redirects=False)
        async with return_request as response:
            if case == "healthy":
                check(response.status == 200, "头像读取失败")
                m.verify_batch(response.headers["Content-Type"], await response.read(), refs, m.by_ref)
            else:
                await unavailable(response)
            status = response.status
        elapsed_ms = round((time.monotonic() - started) * 1000, 3)
        end = time.time()
        check(await business(tenant) == refs, "故障前后成员内容变化")
        check(await fallback_count() == before, "文件请求回退至业务池")
        print(json.dumps(dict(case=case, start=start, end=end, elapsedMs=elapsed_ms, fileStatus=status,
                              members=200, bootstrap=200, distinctRefs=len(refs), fallback=0)))
        if case in ("gateway", "file"):
            check(elapsed_ms < 2500, "文件故障未在缩略图预算内结束")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("case", choices=("healthy", "gateway", "file", "storage"))
    asyncio.run(main(parser.parse_args().case))
