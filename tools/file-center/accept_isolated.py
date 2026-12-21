"""复核默认 MinIO 两种预算的完整隔离报告。缺一组或缺资源证据即失败。"""
import json
import math
import sys
from pathlib import Path

from assess import campaign
from campaign import COLD_COUNTS
from isolation import verify


def validate_resources(row):
    waits = row["dbWaits"]
    if not (row["duration"] - 8 <= waits["sampleSeconds"] <= row["duration"]
            and waits["peakRunning"] >= 1 and waits["lockWaitMs"] >= 0 and waits["lockWaits"] >= 0):
        raise ValueError("主库采样不完整")
    for service in ("auth", "iam", "file", "fileAuth", "fileIam"):
        gc = row["server"][service + "Gc"]
        if (not 0 <= gc["count"] < math.inf or not 0 <= gc["totalMs"] < math.inf
                or not 0 < row["peaks"][service][0] < math.inf):
            raise ValueError("GC 或堆指标不完整 " + service)


def check_pair(hot, low):
    # 两次的被测 File 需要重启，其他服务实例不替换。
    if (hot["after"]["time"] > low["before"]["time"]
            or hot["before"]["topology"] != low["before"]["topology"]):
        raise ValueError("缓存组的时序或分区不一致")
    for name, item in hot["after"]["services"].items():
        other = low["before"]["services"][name]
        if name == "file" and item["instance"] == other["instance"]:
            raise ValueError("低命中组未重启 File")
        if name != "file" and item["instance"] != other["instance"]:
            raise ValueError("非 File 服务已替换 " + name)
    modes = [group["cold"]["profile"].get("fetchMode") for group in (hot, low)]
    if modes[0] != modes[1] or modes[0] not in (None, "cors"):
        raise ValueError("两组入口 Fetch 分组不一致或未知")
    for field in ("authHeapMiB", "clock"):
        if hot["cold"]["profile"][field] != low["cold"]["profile"][field]:
            raise ValueError("两组 Auth 预算或发压时钟不同")


def check_group(folder, cache, evidence):
    def read(suffix):
        file = folder / (cache + suffix + ".jsonl")
        return list(map(json.loads, file.read_text().splitlines()))

    main, extra = read(""), read("-repeat")
    cold = evidence["cold"]
    if (cold["profile"] != main[0]["profile"] or cold["metrics"] != COLD_COUNTS
            or not 0 < cold["wallMs"] < math.inf):
        raise ValueError("冷读记录或授权次数不符")
    verify(evidence["before"], evidence["after"], main + extra)
    for row in main + extra:
        validate_resources(row)
    return campaign(main, extra, "MINIO", cache)


if __name__ == "__main__":
    folder = Path(sys.argv[1])
    data = json.loads((folder / "resources.json").read_text())
    check_pair(data["hot"], data["low"])
    outcomes = {key: check_group(folder, key, data[key]) for key in ("hot", "low")}
    print(outcomes)
    if not all(outcomes.values()):
        sys.exit("默认 MinIO 隔离复验未通过")
