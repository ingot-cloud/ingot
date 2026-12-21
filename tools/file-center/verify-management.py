"""只用于隔离本机平台。复核 PUT 429 续传、治理幂等和已过期公开版本。"""

import asyncio
import hashlib
import json
import os
import re
import ssl
import uuid
from datetime import datetime, timedelta, timezone
from pathlib import Path

import aiohttp

ORIGIN = "https://127.0.0.1:19503"
ROOT = "/api/file/v1/"
UPLOADS = ROOT + "uploads"
FILES = ROOT + "platform/files/"


async def check():
    folder = Path(os.environ["FC2_DIR"])
    login = folder / "platform-client.json"
    if (folder.stat().st_mode | login.stat().st_mode) & 0o077:
        raise PermissionError("临时目录及身份文件必须仅当前用户可读")
    actor = json.loads(login.read_text())
    assert actor["origin"] == ORIGIN
    headers = {
        "Cookie": "; ".join(actor["cookies"].values()), "Origin": ORIGIN,
        "Referer": ORIGIN + "/", "In-Ca-Sig": actor["sig"],
    }
    pdf = (folder / "synthetic.pdf").read_bytes()
    image = (folder / "public.png").read_bytes()
    assert len(pdf) == 64 * 1024**2 and image.startswith(b"\x89PNG")
    connector = aiohttp.TCPConnector(ssl=ssl.create_default_context(cafile=str(folder / "certs/ca.crt")))
    async with aiohttp.ClientSession(connector=connector, cookie_jar=aiohttp.DummyCookieJar()) as c:
        async def api(method, path, body=None, key=None, expected=200):
            h = dict(headers)
            if method != "GET":
                h["Idempotency-Key"] = key or str(uuid.uuid4())
            async with c.request(method, ORIGIN+path, json=body, headers=h, allow_redirects=False) as r:
                result = await r.json()
                if expected == "race":
                    assert r.status in (200, 409)
                    return r.status, result["code"]
                assert r.status == expected, (method, r.status, result.get("code"))
                if expected != 200:
                    return result["code"]
                assert result["code"] == "S0200"
                return result["data"]

        async def upload(payload, count, mime, policy):
            sha = hashlib.sha256(payload).hexdigest()
            body = dict(purpose="platform-file-upload", filename="fixture." + mime.split("/")[1],
                        size=len(payload), contentType=mime, sha256=sha, policyId=policy)
            ids = [(await api("POST", UPLOADS, body))["uploadId"] for _ in range(count)]
            assert len(set(ids)) == count

            async def put(uid):
                h = {**headers, "In-File-Sha256": sha, "Content-Type": mime}
                async with c.put(ORIGIN+"/files/v1/uploads/"+uid, data=payload, headers=h, allow_redirects=False) as r:
                    result = await r.json()
                    if r.status == 429:
                        assert result["code"] == "FileThrottled"
                        return int(r.headers["Retry-After"])
                    assert r.status == 200 and result["code"] == "S0200", (r.status, result.get("code"))
                    receipt = result["data"]
                    assert (receipt["uploadId"], receipt["sha256"], receipt["size"]) == (uid, sha, len(payload))
                    return 0

            delays = await asyncio.gather(*(put(uid) for uid in ids))
            print("PUT", count, "throttled", sum(bool(t) for t in delays), flush=True)
            if count == 4:
                assert sum(bool(t) for t in delays) >= 2
            await asyncio.sleep(max(delays))
            files = []
            for uid, delay in zip(ids, delays):
                if delay:
                    status = await api("GET", UPLOADS+"/"+uid)
                    assert status["uploadId"] == uid and status["state"] == "CREATED" and status["receivedBytes"] == 0
                    assert await put(uid) == 0
                completed = await api("POST", UPLOADS+"/"+uid+"/complete", {"sha256": sha})
                assert completed["uploadId"] == uid and completed["state"] == "BOUND"
                files.append(completed["fileId"])
            assert len(set(files)) == count
            print("BOUND", count, flush=True)
            return files

        await upload(pdf, 4, "application/pdf", "BUSINESS_ATTACHMENT")
        fid, = await upload(image, 1, "image/png", "PUBLIC_RESOURCE")
        path = FILES+fid

        async def change(action=None, until=None):
            meta = await api("GET", path)
            args = dict(expectedVersion=meta["version"], expectedPolicyVersion=meta["policyVersion"], reason="联调复核")
            if action:
                return await api("POST", path+"/actions", dict(args, action=action))
            return await api("PATCH", path, dict(args, accessibleUntil=until))

        async def public(url, live):
            assert re.fullmatch(r"/files/v1/public/[a-f0-9-]{36}/[0-9]+", url)
            async with c.get(ORIGIN+url, allow_redirects=False) as r:
                data = await r.read()
                if live:
                    assert r.status == 200 and data == image
                else:
                    assert r.status in (404, 410) and b"minio" not in data.lower()

        for clear in (False, True):
            await change(until=(datetime.now(timezone.utc)+timedelta(seconds=3)).isoformat())
            old = (await change("PUBLISH"))["publicPath"]
            await public(old, True)
            await asyncio.sleep(3.1)
            await public(old, False)
            await change(until=None if clear else (datetime.now(timezone.utc)+timedelta(minutes=2)).isoformat())
            await public(old, False)
            new = (await change("PUBLISH"))["publicPath"]
            assert old != new
            await public(new, True)
            await public(old, False)
            await change("UNPUBLISH")
        print("expired versions rejected", flush=True)

        meta = await api("GET", path)
        key = str(uuid.uuid4())
        args = dict(expectedVersion=meta["version"], expectedPolicyVersion=meta["policyVersion"],
                    reason="并发幂等", action="DISABLE")
        results = await asyncio.gather(*(api("POST", path+"/actions", args, key, "race") for _ in range(2)))
        assert sorted(results) == [(200, "S0200"), (409, "FileStateConflict")]
        assert (await api("GET", ROOT+"operations/"+key))["state"] == "COMMITTED"
        assert (await api("GET", path))["status"] == "DISABLED"
        assert (await api("POST", path+"/actions", dict(args, reason="另一意图"), key, 409)) == "IdempotencyConflict"
        print("same-key receipt verified", flush=True)


if __name__ == "__main__":
    asyncio.run(check())
