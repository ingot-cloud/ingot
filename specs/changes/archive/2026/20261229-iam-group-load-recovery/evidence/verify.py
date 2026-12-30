"""核对本轮 IAM 逐窗数据、资源采样和计时段，按原场名列出跑满时长且无错误的场次。"""

import json
import sys
from collections import defaultdict
from pathlib import Path

ROOT = Path(__file__).resolve().parent
REPO = next(p for p in ROOT.parents if (p / "tools/iam/group_load_capacity.py").is_file())
sys.path.insert(0, str(REPO / "tools/iam"))
from group_load_capacity import demand


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def check_ledger():
    ledger = read(ROOT / "ledger.json")
    for name in ("authprobe", "grFail", "grmixed"):
        run = ledger[name]
        assert run["tests"] == (1 if name == "authprobe" else 4)
        assert [e["crash"] for e in run["failover"]] == ["false", "true"]
        assert all(e["expiredToDoneMs"] >= e["expiredToClaimMs"] >= 0 for e in run["failover"])
        if name != "authprobe":
            assert run["router"][0]["newPrimaryConfirmedMs"] > 0
    capacity = ledger["grcap"]
    assert capacity["tests"] == 1 and capacity["seed"][0]["rows"] == 100000
    for kind, expected in (("read", 62350), ("rotate", 2220)):
        assert sum(e["samples"] for e in capacity["measurements"] if e["kind"] == kind) == expected
    start, end = capacity["inventory"]
    for q in (start, end):
        assert q["sessions"] == q["activeRefresh"] == 100000 and q["projections"] == 0
    assert end["tokens"] == 204440 and end["consumedRefresh"] == 2220 and end["security"] == 102220


def main():
    if not __debug__:
        raise RuntimeError("校验时请开启 Python 断言")
    check_ledger()
    runs = read(ROOT / "runs.json")
    samples = read(ROOT / "samples.json")
    previous = read(REPO / "specs/changes/archive/2026/20261225-security-storage-lifecycle/phases/23-load-resources.json")
    cases = {k: v for k, v in previous.items() if not v["passed"]}
    windows = defaultdict(list)
    for line in (ROOT / "windows.jsonl").read_text(encoding="utf-8").splitlines():
        row = json.loads(line)
        windows[row["run"]].append(row)
    assert set(runs) == set(windows)
    assert len(cases) == 12 and set(cases) == {r["name"] for r in runs.values()}
    assert set(samples) == {name for name, r in runs.items() if r["database"]}
    passed = defaultdict(list)
    for name, r in runs.items():
        ref = cases[r["name"]]
        duration = ref.get("plannedSeconds", ref["seconds"])
        tag, total, search, druid, scenario, seconds, shards, profile, writers, skew, idle, ready, allocator = r["args"]
        assert tag == name == r["tag"]
        assert 1 <= search <= total <= 12 and 1 <= shards <= 64 and seconds > 0 and seconds % 30 == 0
        assert (druid, scenario, profile, writers, skew) == (
            ref["pool"] == "Druid", ref["scenario"], ref["profile"], ref["writers"], ref["skew"])
        rows = windows[tag]
        assert len(rows) == r["windows"] and r["revoked"] == 24 and min(r["visible"]) > 0
        for i, row in enumerate(rows, 1):
            assert row["case"] == scenario and row["window"] == i and row["seconds"] == 30
            assert row["startMs"] == rows[0]["startMs"] + (i - 1) * 30000
            assert row["ok"] + row["rejected"] + row["failed"] == row["scheduled"] == 3000
            assert row["writes"] == 150 * writers and 0 <= row["endPending"] <= 192
            assert len(row["nodes"]) == 3 and sum(n["ok"] for n in row["nodes"]) == row["ok"]
            if r["passed"]:
                assert row["finishedInWindow"] >= 2850
                assert [n["ok"] for n in row["nodes"]] == ([2400, 300, 300] if skew else [1000] * 3)
        for field in ["ok", "writes", "rejected", "failed"]:
            assert r[field] == sum(row[field] for row in rows)
        remaining = seconds - len(rows) * 30
        assert remaining >= 0 and r["unscheduled"] == {"reads": remaining * 100, "writes": remaining * 5 * writers}
        assert r["passed"] == (not remaining and not r["rejected"] and not r["failed"] and not r["overloadedAtSeconds"])
        db = r["database"]
        if db:
            raw = samples[tag]
            assert len(raw["rows"]) == db["samples"] and len(raw["idleRows"]) == db["idleSamples"]
            assert all(0 <= s[0] <= 30000 * len(rows) for s in raw["rows"])
            assert all(s[0] > 30000 * len(rows) for s in raw["idleRows"])
            assert db["cpu60"] == demand(raw)
        assert r["bufferMiB"] == (512 if "_large" in name else 128)
        if r["name"] == "w22coupled" and r["passed"]:
            assert r["build"]["passed"] and r["build"]["relativeMs"] <= 0
        if r["name"] == "restrictedHour" and r["passed"] and seconds == duration:
            assert [e["window"] for e in r["auth"]] == [32, 55]
            for event in r["auth"]:
                assert event["startedMs"] // 30000 == event["window"] - 1
                assert len(event["claimDoneMs"]) == 2
        if r["passed"] and seconds == duration:
            if r["name"] in ("s23settled2h", "s23bounded2h"):
                assert r["quietBefore"]["length"] >= 5
                assert r["quietBefore"]["compress"] == r["quietBefore"]["swap"] == 0
            if seconds >= 3600:
                assert db["idleSamples"] > 0 and idle == 180
            passed[r["name"]].append(tag)
    for name in cases:
        print(name, ", ".join(passed.get(name, [])) or "未通过")
    print(f"逐窗核对完成，共 {len(runs)} 场，{sum(map(len, windows.values()))} 窗。满足原时长和请求量的场景 {len(passed)}/12")
    print("参数、前置检查、外部干扰和宿主状态见报告，须单独核对。")
    assert set(passed) == set(cases)
    assert sum(len(group) for group in windows.values()) == 2539
    assert sum(r["passed"] for r in runs.values()) == 19 and len(runs) == 51


if __name__ == "__main__":
    main()
