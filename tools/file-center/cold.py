"""独立实例池重启后，经真实 IAM 和浏览器同源入口验证第一批 50 张图片。"""
import asyncio
import json
import sys

import measure as m
from campaign import COLD_COUNTS


async def main():
    if not m.split or not m.management:
        raise RuntimeError("需要 P3 独立实例池和平台夹具")
    m.affinity(m.layout, "fileLoad", bind=True)
    refs, _ = await m.fixtures(sys.argv[1])
    async with m.client() as c, m.aiohttp.ClientSession() as mc:
        if await m.metric(mc, 6, "ingot.file.thumbnail.cached") != 0:
            raise ValueError("不是空缓存")
        before = await m.metrics(mc)
        start = m.now()
        async with c.post(m.base + m.batch, json={"refIds": refs, "size": "SMALL"},
                          allow_redirects=False) as r:
            if r.status != 200:
                raise RuntimeError("冷读失败 " + str(r.status))
            m.verify_batch(r.headers["Content-Type"], await r.read(), refs, m.by_ref)
        delta = m.now() - start
        after = await m.metrics(mc)
        diff = {key: after[key] - before[key] for key in COLD_COUNTS}
        print(json.dumps({"metrics": diff, "wallMs": round(delta*1000, 3), "profile": m.frozen}))
        if diff != COLD_COUNTS:
            raise ValueError("冷读、分流或在线授权次数不符")


if __name__ == "__main__":
    asyncio.run(main())
