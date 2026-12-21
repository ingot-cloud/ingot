"""隔离业务发生器的低频晚发对照。专用窗口名，不能用于正式基线、预热或混合矩阵。"""

import argparse
import json
from pathlib import Path

from assess_pilot import audit
from direct_affinity import layout_file, validate_partition
from direct_campaign import Window
from direct_pilot import pilot
from direct_slo import require

PLAN = tuple(
    Window("wake-" + mode, 60, 2) for mode in ("normal", "early", "early", "normal")
)


def evaluate(rows):
    require(len(rows) == len(PLAN), "唤醒对照不完整")
    result = []
    previous = None
    for index, (spec, row) in enumerate(zip(PLAN, rows, strict=True)):
        require(
            row.get("authFile") is True and row.get("iamFile") is True,
            "需要双专池分区诊断",
        )
        cpu = row.get("emitterCpuNs")
        require(
            type(cpu) is int and 0 < cpu <= spec.seconds * 10**9,
            "缺少业务发生器 CPU 用量",
        )
        previous = validate_partition(row, rows[0]["profile"]["topology"], previous)
        if index:
            require(rows[index - 1]["window"][1] <= row["window"][0], "对照窗口重叠")
        values = audit(index, spec, row, "hot")
        if index:
            require(
                rows[index - 1]["receiverGates"][1] == row["receiverGates"][0],
                "窗间发生额外文件访问",
            )
        result.append(
            {
                "seq": index,
                "mode": spec.mode,
                "emitterCpuMs": cpu / 1e6,
                "results": values,
            }
        )
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("samples", type=Path)
    parser.add_argument("--collect", action="store_true")
    args = parser.parse_args()
    if args.collect:
        pilot(
            Path("/fixture"),
            args.samples,
            PLAN,
            http=True,
            layout=layout_file(Path("/layout.json")),
            progress=Path("/sampling/now"),
            gates=True,
            iam_file=True,
            auth_file=True,
        )
    print(
        json.dumps(
            evaluate([json.loads(s) for s in args.samples.read_text().splitlines()]),
            indent=2,
        )
    )
