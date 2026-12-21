"""直连 B 容量诊断。用两个空闲边界核对三个接收实例的文件专用准入增量。"""

import asyncio

from direct_cold import AUTH_FILE_PORT, IAM_FILE_PORT, metric
from direct_slo import require

PORTS = {"auth": 19620, "iam": 19621, "member": 19622}
COUNTERS = ("accepted", "rejected", "aborted", "expired")
METRICS = (*COUNTERS, "peak", "active")


async def snapshot(client, *, iam_file=False, auth_file=False):
    async def inspect(port):
        # 固定按端口逐个采集，同端口不并发占用回环转发器。
        return {key: await metric(client, port, "ingot.file.receiver." + key) for key in METRICS}

    endpoints = dict(PORTS, iam=IAM_FILE_PORT) if iam_file else PORTS
    if auth_file:
        endpoints = dict(endpoints, auth=AUTH_FILE_PORT)
    return dict(
        zip(
            endpoints,
            await asyncio.gather(*(inspect(p) for p in endpoints.values())),
            strict=True,
        )
    )


def verify_gates(pair, counters):
    """peak 是进程启动以来的高水位，只检查单调性。异常时保留原始边界。"""
    require(isinstance(pair, list) and len(pair) == 2, "缺少接收端准入边界")
    for snap in pair:
        require(isinstance(snap, dict) and set(snap) == set(PORTS), "接收端覆盖不全")
        for state in snap.values():
            require(
                isinstance(state, dict)
                and set(state) == set(METRICS)
                and all(type(n) is int and n >= 0 for n in state.values())
                and state["active"] == 0
                and state["peak"] <= state["accepted"],
                "接收端未排空或指标无效",
            )
    before, after = pair
    deltas = {}
    for role in PORTS:
        require(
            all(after[role][k] >= before[role][k] for k in METRICS),
            "接收端指标倒退 " + role,
        )
        delta = {key: after[role][key] - before[role][key] for key in COUNTERS}
        require(
            not (delta["rejected"] or delta["aborted"] or delta["expired"]),
            "接收端拒绝、取消或超时 " + role,
        )
        require(not delta["accepted"] or after[role]["peak"] > 0, "有接收记录但没有占用峰值")
        deltas[role] = delta["accepted"]
    require(
        all(
            type(counters.get(key)) is int and counters[key] >= 0
            for key in ("session", "authorityTotal", "businessBff", "batch")
        ),
        "接收端缺少独立计数",
    )
    access = counters["authorityTotal"] - counters["businessBff"]
    require(
        access >= 0 and deltas["auth"] == counters["session"] + access,
        "Auth 专口与在线核验计数不符",
    )
    require(deltas["iam"] >= counters["batch"], "IAM 专口缺少来源批查")
    if not counters["session"] and not access:
        require(not any(deltas.values()), "无文件授权时存在额外接收")
    return deltas


def verify_iam_fixture(accepted, expected):
    """只用于已逐类校准的专池合成夹具。不得将这些系数推广到其他业务。"""
    t, d, l_count = (expected[k] for k in ("photos", "directory", "download"))
    require(
        accepted
        == {
            "auth": 4 * t + 9 * d + 14 * l_count,
            "iam": 2 * t + 6 * d + 10 * l_count,
            "member": d + 2 * l_count,
        },
        "专池接收次数与本次夹具不符",
    )


def check_auth_split(counters):
    """业务和专池分别闭合，禁止跨实例挪用调用计数。"""
    require(
        all(
            type(counters.get(k)) is int and counters[k] >= 0
            for k in (
                "businessAccess",
                "fileAccess",
                "businessSession",
                "fileBff",
                "businessBff",
                "authorityTotal",
            )
        )
        and counters["businessSession"] == counters["fileBff"] == 0
        and counters["businessAccess"] == counters["businessBff"]
        and counters["fileAccess"] + counters["businessAccess"] == counters["authorityTotal"],
        "Auth 业务和文件核验缺失或跨池",
    )
