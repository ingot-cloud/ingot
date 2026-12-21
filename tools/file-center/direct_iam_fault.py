"""在独占合成站点对照 IAM 或 Auth 专池在线、停机和恢复。脚本不启停任何进程。"""

import argparse
import asyncio
import json
import ssl
from pathlib import Path

from avatars import verify_batch
from direct_campaign import Window
from direct_cold import CROSS_IAM, metric_session, snapshot
from direct_measure import materials, window
from direct_slo import require


def valid_denial(message, *, auth_file=False):
    if auth_file:
        return message == {
            "code": "AuthorizationUnavailable",
            "message": "文件请求未完成",
        }
    # InTokenAuthFilter 拒绝时返回统一错误体，控制器不会收到请求。
    return (
        isinstance(message, dict)
        and set(message) == {"code", "success", "message", "data"}
        and message["code"] == "AuthorizationUnavailable"
        and message["success"] is False
        and message["data"] is None
        and message["message"] == "暂时无法加载有效授权，请稍后重试"
    )


def verify_fault(data):
    auth_file = data.get("authFile", False)
    dual_iam = data.get("dualIam", False)
    require(
        type(auth_file) is bool and type(dual_iam) is bool and not (auth_file and dual_iam), "专池模式不符"
    )
    if data["stage"] == "prime":
        require(
            data["statuses"] == [200]
            and data["verified"] == 1
            and data["businessDelta"] == 0
            and (
                data["sessionAfterRestart"] == 1 and data["accessAfterRestart"] == 3
                if auth_file
                else data["batchAfterRestart"] == 1
            ),
            "专池首批未恢复或发生跨池",
        )
        return
    unavailable = data["stage"] == "offline"
    require(data["stage"] in ("before", "offline", "restored"), "故障阶段不符")
    require(data["businessOK"] == 8, "故障阶段业务请求失败")
    require(
        data["statuses"] == ([503, 503] if unavailable else [200, 200]),
        "文件响应状态不符",
    )
    require(data["verified"] == 2, "未核对完整头像或拒绝响应")
    delta = data["delta"]
    expected = {
        "members": 4,
        "bootstrap": 4,
        "control": 2,
        "businessGateway": 8,
        "gateway": 0,
        "session": 2,
        "transfer": 0 if unavailable else 2,
        "batch": 0 if unavailable else 2,
    }
    if auth_file:
        expected.update(dict.fromkeys(CROSS_IAM, 0))
        expected.update(businessBff=8, authorityTotal=8 if unavailable else 14)
        if unavailable:
            # 缺席的 Auth 专口没有指标。只用业务 Auth 自身的计数排除回落。
            expected.update(gets=0, hits=0, session=0, control=0)
        else:
            expected.update(businessAccess=8, fileAccess=6, businessSession=0, fileBff=0)
    elif unavailable:
        expected.update(gets=0, hits=0, authorityTotal=10, businessBff=8)
        if dual_iam:
            expected.update(businessAccess=8, fileAccess=2, businessSession=0, fileBff=0)
    else:
        expected.update(dict.fromkeys(CROSS_IAM, 0))
        if dual_iam:
            expected.update(
                businessAccess=8, fileAccess=6, authorityTotal=14, businessBff=8, businessSession=0, fileBff=0
            )
    require(
        all(type(delta.get(k)) is int and delta[k] == v for k, v in expected.items()),
        "跨池、来源或业务接收次数不符",
    )


async def run(folder, stage, *, auth_file=False, dual_iam=False):
    require(not (auth_file and dual_iam), "每次仅停一个专池")
    inputs = materials(folder)
    headers, rows, _ = inputs
    refs = [item[1] for item in rows[:50]]
    avatars = json.loads((folder / "avatar.json").read_bytes())
    by_ref = {item["refId"]: item for item in avatars.values()}
    ctx = ssl.create_default_context(cafile=str(folder / "ca.crt"))
    offline = stage == "offline"
    prime = stage == "prime"
    results = {"stage": stage, "businessOK": 0, "statuses": [], "verified": 0}
    if dual_iam:
        results["dualIam"] = True
    if auth_file:
        results["authFile"] = True
    async with metric_session(ctx, partitioned=True) as client:
        # 停机时只能读取业务实例的 batch，要求仍为零。不得补写缺失的专池指标。
        # 首批前新进程的 HTTP 指标还不存在。先取业务计数，事后要求专池实测累计恰好一批。
        start = await snapshot(
            client,
            iam_file=auth_file or not (offline or prime),
            auth_file=dual_iam or (auth_file and not (offline or prime)),
        )
        for i in range(1 if prime else 2):
            async with client.post(
                "https://127.0.0.1:19504/api/file/v1/thumbnails/batch",
                headers={**headers, "Sec-Fetch-Mode": "cors"},
                json={"size": "SMALL", "refIds": refs},
                allow_redirects=False,
            ) as response:
                body = await response.read()
                results["statuses"].append(response.status)
                if offline and response.status == 503 and response.content_type == "application/json":
                    if valid_denial(json.loads(body), auth_file=auth_file):
                        results["verified"] += 1
                elif not offline and response.status == 200:
                    verify_batch(response.headers["Content-Type"], body, refs, by_ref)
                    results["verified"] += 1
            if prime:
                if results["verified"] == 1:
                    first = await snapshot(client, iam_file=True, auth_file=auth_file or dual_iam)
                    if auth_file:
                        results.update(
                            sessionAfterRestart=first["session"],
                            accessAfterRestart=first["fileAccess"],
                            businessDelta=first["businessSession"]
                            - start["session"]
                            + first["businessAccess"]
                            - start["authorityTotal"],
                        )
                    else:
                        results.update(
                            batchAfterRestart=first["batch"],
                            businessDelta=first["businessBatch"] - start["batch"],
                        )
                return results
            business = await window(i, Window("base", 1, 2), ctx, inputs)
            results["businessOK"] += sum(row[3] for row in business["observations"])
        end = await snapshot(
            client,
            iam_file=auth_file or not offline,
            auth_file=dual_iam or (auth_file and not offline),
        )
        results["delta"] = {key: end[key] - value for key, value in start.items()}
    return results


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    parser.add_argument("stage", choices=("before", "offline", "prime", "restored"))
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--dual-iam", action="store_true", help="双专池模式，仅停文件 IAM")
    mode.add_argument("--auth-file", action="store_true", help="双专池模式，仅停文件 Auth")
    args = parser.parse_args()
    record = asyncio.run(run(args.folder, args.stage, auth_file=args.auth_file, dual_iam=args.dual_iam))
    print(json.dumps(record))
    verify_fault(record)
