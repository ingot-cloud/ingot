"""FC1 B 固定夹具的逐请求及独立累计计数。仅使用窗内编号和分类，不保存请求标识。"""

from collections import Counter

from direct_campaign import direct_counts
from direct_slo import require

KINDS = ("photos", "directory", "download", "public")
EMPTY = ("failures", "original.gets", "generation.failures", "generated")


def verify_storage(metrics, photos, cache):
    require(cache in ("cold", "hot", "low", "warm"), "未知缓存档")
    for key in ("gets", "hits", *EMPTY):
        require(type(metrics[key]) is int and metrics[key] >= 0, "派生图采样不完整")
    require(not any(metrics[k] for k in EMPTY), "发生错误或回退原图")
    require(metrics["gets"] + metrics["hits"] == 50 * photos, "头像负载不符")
    if cache == "cold":
        require(photos == 1 and metrics["gets"] == 50, "冷读未覆盖 50 个不同键")
    if cache == "hot":
        require(not metrics["gets"], "热读有回源")
    if cache == "low":
        require(metrics["gets"] >= 25 * photos, "低命中负载不足")


def verify_totals(metrics, counts, cache):
    wanted = direct_counts(*(counts[k] for k in KINDS))
    business = counts["members"] + counts["bootstrap"] + counts["linked"]
    # 独立接收计数包括共享端的总量，禁止把额外列表并入业务计时样本。
    totals = dict(
        wanted,
        members=counts["members"] + counts["linked"],
        bootstrap=counts["bootstrap"],
        authorityTotal=business + wanted["access"],
        businessBff=business,
        businessGateway=business,
    )
    require(
        all(type(metrics[key]) is int and metrics[key] == value for key, value in totals.items()),
        "独立接收计数与计划不符",
    )
    verify_storage(metrics, counts["photos"], cache)


def verify_requests(observed, counts, pages):
    """由受信边界关联完毕后打出窗内编号，未关联记录和重复记录必须计为失败。"""
    require(
        set(counts) == set(KINDS) | {"members", "bootstrap", "linked"}
        and all(type(n) is int and n >= 0 for n in counts.values()),
        "负载计数不完整",
    )
    require(len(pages) == len(set(pages)) == 4, "四页夹具必须不同")
    seen = Counter()
    for row in observed:
        kind = row["kind"]
        require(
            kind in counts and type(row["seq"]) is int and seen[kind] == row["seq"] < counts[kind],
            "重复请求、丢样、乱序或错误归因",
        )
        seen[kind] += 1
        require(
            row["status"] == 200
            and row["verified"] is True
            and row["unmatched"] == 0
            and row["context"] is False,
            "请求未通过核验",
        )
        expected = direct_counts(*(int(kind == k) for k in KINDS))
        require(
            row["file"] == expected and all(type(v) is int for v in row["file"].values()),
            "单请求文件调用链不符",
        )
        business = kind in ("members", "bootstrap", "linked")
        require(
            row["business"] == dict.fromkeys(("gateway", "bff", "access", "iam"), int(business))
            and all(type(v) is int for v in row["business"].values()),
            "单请求业务调用链不符",
        )
        require(row["pool"] == ("business" if business else "file"), "跨池回退")
        if kind in ("photos", "linked"):
            require(
                row["visible"] == pages[row["seq"] % 4] and row["items"] == 50, "四页可见集或头像顺序不符"
            )
        if kind == "photos" and counts["linked"]:
            require(row["listSeq"] == row["seq"] and row["listReady"] is True, "联动列表未准时或被复用")
    require(all(seen[k] == n for k, n in counts.items()), "丢失请求")


def cold(metrics):
    counts = dict.fromkeys(("members", "bootstrap", "linked", *KINDS), 0)
    counts["photos"] = 1
    verify_totals(metrics, counts, "cold")
