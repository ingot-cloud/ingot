"""验证独立 P2/P3 站点的下载并发上限、错误响应和取消回收。"""

import asyncio
import sys

import measure as m


def check(condition, reason):
    if not condition:
        raise RuntimeError(reason)


async def throttled(response, navigation=False):
    async with response:
        check(response.status == 429, "额外的下载应返回 429")
        check("Content-Disposition" not in response.headers, "错误页不应被当作附件")
        check(response.headers.get("Retry-After") == "3", "缺少预期的重试提示")
        check("no-store" in response.headers.get("Cache-Control", ""), "限流响应禁止缓存")
        if navigation:
            check(response.content_type == "text/html", "导航应返回 HTML")
            check("请求过于频繁" in await response.text(), "未收到统一提示")
        else:
            check((await response.json())["code"] == "FileThrottled", "缺少限流专码")


async def main(task):
    refs, path = await m.fixtures(task)
    url = m.download_base + path
    async with m.client(m.download_headers) as client, m.client() as tenant:
        # 保持五路下载，不读正文。客户端自带的分类头不得影响可信入口。
        def download(**headers):
            return client.get(url, headers={"X-FC-Download": "ignore", **headers}, allow_redirects=False)

        async def start():
            return await download()

        running = await asyncio.gather(*(start() for _ in range(6)))
        try:
            check(sum(r.status == 200 for r in running) == 5, "五路下载并发额度异常")
            await throttled(next(r for r in running if r.status != 200))
            # 让启动速率额度恢复，确认并发额度仍生效。
            await asyncio.sleep(0.7)
            await throttled(await download(Range="bytes=0-1023"))
            await throttled(await download(**{"Sec-Fetch-Mode": "navigate"}), navigation=True)
            async with client.head(url, allow_redirects=False) as r:
                check(r.status == 200 and r.content_length == m.length, "HEAD 不应占用下载名额")
            async with download(Cookie="") as r:
                check(r.status in (401, 403), "匿名请求应先被拒绝")
            for api in (m.boot, m.listing):
                async with tenant.get(m.base + api, allow_redirects=False) as r:
                    check(r.status == 200 and (await r.json())["code"] == "S0200", "业务接口不可用")
            async with tenant.post(
                m.base + m.batch, json={"refIds": refs, "size": "SMALL"}, allow_redirects=False
            ) as r:
                check(r.status == 200, "缩略图批次未完成")
                m.verify_batch(r.headers["Content-Type"], await r.read(), refs, m.by_ref)
        finally:
            for response in running:
                response.close()

        await asyncio.sleep(1.5)
        async with download(Range="bytes=0-1023") as r:
            check(r.status == 206, "取消后下载额度未释放")
            with m.blob.open("rb") as source:
                check(await r.read() == source.read(1024), "Range 内容不符")
        print("5 路下载、超限响应、匿名拒绝、业务隔离和取消后 Range 校验通过")


if __name__ == "__main__":
    asyncio.run(main(sys.argv[1]))
