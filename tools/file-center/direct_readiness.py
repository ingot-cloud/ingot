"""只供隔离合成夹具使用的启动检查。必须保留失败，不可替换正式预热和压力窗口。"""

import argparse
import asyncio
import json
from collections import Counter
from dataclasses import dataclass
from pathlib import Path

from assess_pilot import audit, verify_schedule
from direct_affinity import layout_file, validate_partition
from direct_campaign import CACHES, Window, diagnostic, matrix
from direct_cold import AUTH_FILE_PORT, IAM_FILE_PORT
from direct_pilot import pilot
from direct_slo import require


@dataclass(frozen=True)
class Step:
    rate: int
    batches: int
    directories: int
    seconds: int
    mode: str = "readiness"
    linked: bool = False

    def counts(self, downloads):
        require(not downloads, "准备阶段混入下载")
        return {
            "members": self.rate * self.seconds,
            "bootstrap": self.rate * self.seconds,
            "linked": 0,
            "photos": self.batches * self.seconds,
            "directory": self.directories * self.seconds,
            "public": 5 * self.seconds,
            "download": 0,
        }


PLAN = (Step(5, 2, 1, 12), Step(10, 5, 2, 12), Step(25, 10, 2, 18))


def attribution(row):
    outcomes = row.get("outcomes")
    require(type(outcomes) is list, "缺少定时请求状态")
    schedule = {(kind, i): (begin, end) for kind, i, begin, end in row["timingUs"]}
    require(
        len(schedule) == len(outcomes) == len(row["timingUs"]), "定时请求和状态总数不符"
    )
    counts = {k: Counter() for k in ("linked", "photos", "directory", "public")}
    rejected = []
    for kind, i, status, edge in outcomes:
        require(
            kind in counts
            and type(i) is int
            and i >= 0
            and type(status) is int
            and 100 <= status <= 599
            and type(edge) is bool
            and (not edge or status == 429),
            "状态样本无效",
        )
        require((kind, i) in schedule, "状态重复或请求未发出")
        begin, end = schedule.pop((kind, i))
        counts[kind][str(status)] += 1
        if status == 429:
            rejected.append(
                {"kind": kind, "index": i, "edge": edge, "elapsedUs": end - begin}
            )
    for kind, observed in counts.items():
        require(dict(observed) == row["results"][kind], "状态与累计计数不符")
    before, after = row["receiverGates"]
    return {
        "rejected": rejected,
        "receiverRejects": {
            role: after[role]["rejected"] - before[role]["rejected"]
            for role in ("auth", "iam", "member")
        },
    }


def warm_rejections(row):
    """用同类请求相对发送时刻复原客户端重叠，不推断入口实际占用或单次拒绝方。"""
    require(row["scenario"] == "warm" and row["linked"] is False, "仅诊断固定引用预热")
    spec = Window("warm", row["seconds"], row["rate"])
    counts = spec.counts(sum(row["verifiedBySlot"]))
    verify_schedule(row["timingUs"], counts)
    findings = attribution(row)
    periods = {}
    for kind, i, begin, end in row["timingUs"]:
        # 同一调度器内的固定起点偏移相消。
        due = i * spec.seconds * 1_000_000 // counts[kind]
        periods.setdefault(kind, {})[i] = (due + begin, due + end)
    for item in findings["rejected"]:
        times = periods[item["kind"]]
        start = times[item["index"]][0]
        item["clientOverlap"] = sum(a < start < b for a, b in times.values())
    return findings


def split_layout(deployment):
    require(deployment in ("standard", "enhanced"), "未知的单机部署档")
    return deployment == "enhanced"


def check_layout(row, deployment):
    split = split_layout(deployment)
    require(
        row.get("authFile", False) is split and row.get("iamFile", False) is split,
        "启动实例与部署档不符",
    )


def verify(rows, deployment="enhanced"):
    require(len(rows) == len(PLAN), "启动检查未完成")
    for index, (step, row) in enumerate(zip(PLAN, rows, strict=True)):
        check_layout(row, deployment)
        audit(index, step, row, "hot")
        require(not attribution(row)["rejected"], "启动出现拒绝")
        if index:
            require(
                rows[index - 1]["receiverGates"][-1] == row["receiverGates"][0],
                "检查间存在其他文件请求",
            )


# 仅部署在隔离实验的管理转发器，启动时钟只能用于同一实例连续性核对。
ROLES = {
    "auth": 19620,
    "iam": 19621,
    "member": 19622,
    "file": 19623,
    "gateway": 19626,
    "iamFile": IAM_FILE_PORT,
    "authFile": AUTH_FILE_PORT,
}
WARM = diagnostic()[0]


def ports(deployment):
    if split_layout(deployment):
        return ROLES
    return {k: v for k, v in ROLES.items() if k not in ("authFile", "iamFile")}


async def start_times(client, deployment):
    roles = ports(deployment)
    async def read(port):
        scheme = "http" if port == 19626 else "https"
        url = f"{scheme}://127.0.0.1:{port}/actuator/metrics/process.start.time"
        async with client.get(url, allow_redirects=False) as r:
            require(r.status == 200, "无法确认 JVM 启动时间")
            (value,) = (await r.json())["measurements"]
            stamp = value["value"]
            require(
                value["statistic"] == "VALUE"
                and type(stamp) in (int, float)
                and 0 < stamp < 10**11,
                "非法 JVM 启动时间",
            )
            return round(stamp * 1000)

    return dict(
        zip(
            roles, await asyncio.gather(*(read(p) for p in roles.values())), strict=True
        )
    )


def same_epoch(previous, boundary, gates, background, deployment="enhanced"):
    starts = boundary["startMs"]
    require(
        set(starts) == set(ports(deployment))
        and all(type(t) is int and t > 0 for t in starts.values()),
        "JVM 启动标记不完整",
    )
    require(
        all(type(n) is int and n >= 0 for n in boundary["counts"].values()),
        "初始计数无效",
    )
    require(all(role["active"] == 0 for role in gates.values()), "接收端未排空")
    if previous is None:
        return
    prior = previous["continuity"]
    require(prior["endMs"] == starts, "检查期间 JVM 已更换")
    require(previous["receiverGates"][-1] == gates, "检查间存在其他文件请求")
    require(
        previous["background"][-1]["run"] == background["run"], "独立背景进程已更换"
    )
    require(
        {k: prior["counts"][k] + v for k, v in previous["counters"].items()}
        == boundary["counts"],
        "检查间业务或文件计数变化",
    )


def validate_step(index, row, previous, layout, cache, warm, deployment):
    spec = PLAN[index] if index < len(PLAN) else warm
    check_layout(row, deployment)
    audit(index if index < len(PLAN) else 0, spec, row, cache)
    require(not attribution(row)["rejected"], "启动出现拒绝")
    state = row["continuity"]
    require(set(state["counts"]) == set(row["counters"]), "计数器不完整")
    same_epoch(previous, state, row["receiverGates"][0], row["background"][0], deployment)
    require(state["startMs"] == state["endMs"], "窗内 JVM 已更换")
    validate_partition(row, layout, previous["background"][-1] if previous else None)
    if previous:
        require(previous["window"][1] <= row["window"][0], "启动与预热窗口重叠")


class LaunchGuard:
    """仅串联三档准备和原始预热。任何一次失败立即终止，不复用外部历史文件。"""

    def __init__(self, layout, cache="hot", linked=False, deployment="enhanced"):
        self.deployment = deployment
        self.split = split_layout(deployment)
        require(cache in CACHES and type(linked) is bool, "准备档参数错误")
        self.cache = cache
        self.warm = matrix(linked)[0]
        self.layout = layout
        self.previous = None
        self.completed = 0

    async def before(self, client, gates, counts, background):
        state = {"startMs": await start_times(client, self.deployment), "counts": counts}
        same_epoch(self.previous, state, gates, background, self.deployment)
        return state

    async def finish(self, client, row):
        row["continuity"]["endMs"] = await start_times(client, self.deployment)
        self.accept(row)

    def accept(self, row):
        require(self.completed <= len(PLAN), "重复预热")
        validate_step(
            self.completed, row, self.previous, self.layout, self.cache, self.warm, self.deployment
        )
        self.previous = row
        self.completed += 1


def verify_launch(prep, warm, *, cache="hot", linked=False, deployment="enhanced"):
    require(len(prep) == len(PLAN), "准备档数不完整")
    guard = LaunchGuard(prep[0]["profile"]["topology"], cache, linked, deployment)
    for row in [*prep, warm]:
        guard.accept(row)


def launch(prep, target, *, warm_only=False, full=False, cache="hot", linked=False, deployment="enhanced"):
    require(not (warm_only and full), "完整矩阵不能只执行预热")
    require(full or (cache == "hot" and not linked), "低命中和联动需独立执行完整矩阵")
    require(
        prep.resolve() != target.resolve()
        and not prep.exists()
        and not target.exists(),
        "输出文件需独立且不存在",
    )
    layout = layout_file(Path("/layout.json"))
    guard = LaunchGuard(layout, cache, linked, deployment)
    options = {
        "http": True,
        "layout": layout,
        "progress": Path("/sampling/now"),
        "gates": True,
        "iam_file": guard.split,
        "auth_file": guard.split,
        "guard": guard,
    }
    pilot(Path("/fixture"), prep, PLAN, **options)
    require(guard.completed == len(PLAN), "准备尚未完成")
    plan = matrix(linked) if full else ([WARM] if warm_only else diagnostic())
    pilot(Path("/fixture"), target, plan, **options)
    require(guard.completed == len(PLAN) + 1, "完整预热尚未通过")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("samples", type=Path)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--collect", action="store_true")
    mode.add_argument(
        "--diagnose-warm",
        action="store_true",
        help="只报告固定引用预热的拒绝，不作合格判定",
    )
    mode.add_argument(
        "--launch",
        type=Path,
        help="同进程串联三档准备和单机压力，指定独立压力输出",
    )
    mode.add_argument("--replay", type=Path, help="复算与压力首窗的交接")
    parser.add_argument(
        "--warm-only",
        action="store_true",
        help="配合 --launch 单独复核冷启动到完整预热",
    )
    parser.add_argument(
        "--matrix", action="store_true", help="启动后执行本机 51 窗诊断"
    )
    parser.add_argument("--cache", choices=tuple(CACHES), default="hot")
    parser.add_argument(
        "--linked", action="store_true", help="完整矩阵使用真实列表联动"
    )
    parser.add_argument("--deployment", choices=("standard", "enhanced"), default="enhanced")
    args = parser.parse_args()
    if args.matrix and (not args.launch or args.warm_only):
        parser.error("--matrix 仅用于完整 --launch")
    if (args.linked or args.cache != "hot") and not (args.matrix or args.replay):
        parser.error("低命中和联动要求 --matrix 或 --replay")
    if args.warm_only and not args.launch:
        parser.error("--warm-only 必须与 --launch 一起使用")
    if args.launch:
        launch(
            args.samples,
            args.launch,
            warm_only=args.warm_only,
            full=args.matrix,
            cache=args.cache,
            linked=args.linked, deployment=args.deployment,
        )
    if args.collect:
        pilot(
            Path("/fixture"),
            args.samples,
            PLAN,
            http=True,
            layout=layout_file(Path("/layout.json")),
            progress=Path("/sampling/now"),
            gates=True,
            iam_file=split_layout(args.deployment),
            auth_file=split_layout(args.deployment),
        )
    rows = [json.loads(line) for line in args.samples.read_text().splitlines()]
    if args.launch or args.replay:
        with (args.launch or args.replay).open() as stream:
            verify_launch(
                rows,
                json.loads(stream.readline()),
                cache=args.cache,
                linked=args.linked, deployment=args.deployment,
            )
    elif args.diagnose_warm:
        print(json.dumps(warm_rejections(rows[0]), indent=2))
    else:
        verify(rows, args.deployment)
