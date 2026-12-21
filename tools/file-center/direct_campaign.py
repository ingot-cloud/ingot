"""P3-05 B 直连组。不可把 A 的 Gateway 指标、额外列表或专项拼入原矩阵。"""

import json
from dataclasses import asdict, dataclass

from campaign import repeat, series

CACHES = {"hot": 128, "low": 1}
SIZES = ((25, 60), (2, 60), (10, 35), (25, 35))
VERSION = "FC1-B-1"


@dataclass(frozen=True)
class Window:
    mode: str
    seconds: int
    rate: int
    linked: bool = False

    def counts(self, downloads):
        """下载从五个流实际收完且摘要核对正确的份数取得，跨窗尾部单列。"""
        if type(downloads) is not int or downloads < 0:
            raise ValueError("下载计数无效")
        full = self.mode in ("warm", "mix")
        if bool(downloads) != (full or self.mode in ("large", "pair")):
            raise ValueError("下载计划与完成数不符")
        return {
            "members": self.seconds * self.rate,
            "bootstrap": self.seconds * self.rate,
            "linked": self.seconds * 10 if self.linked else 0,
            "photos": self.seconds * 10 if full or self.mode in ("photos", "pair") else 0,
            "directory": self.seconds * 2 if full or self.mode == "directory" else 0,
            "public": self.seconds * 5 if full or self.mode == "public" else 0,
            "download": downloads,
        }


def stability(linked=False):
    return [Window("prime", 60, 25, linked)] + [
        Window("base", sec, rate, linked) for rate, sec in SIZES for _ in range(3)
    ]


def matrix(linked=False):
    return [Window(*params, linked) for params in (*series(), *repeat())]


def single_host_sample():
    """固定的联动抽样，仅供当前主机排查，不得拼入完整矩阵。"""
    return [Window(mode, 20, 25, True) for mode in ("base", "mix", "base")]


def diagnostic(linked=False, components=False, recovery=False):
    """独立诊断，不替换正式矩阵中的预热、主窗或复测窗。"""
    if recovery:
        if components:
            raise ValueError("拆分与基线恢复须独立采样")
        return [Window("base", 35, 25, linked) for _ in range(3)]
    if components:
        modes = ("base", "photos", "large", "directory", "public", "base")
        return [Window(mode, 35, 25, linked) for mode in modes]
    plan = matrix(linked)
    return [plan[0], *plan[-5:]]


def supplemental(linked=False):
    # 每轮 2 RPS 正反序包含独立的前、中、后三个基线。
    return [[w for w in matrix(linked) if w.rate == 2] for _ in range(2)]


def special():
    pairs = {
        k: ["base", k, "base"]
        for k in ("upload", "bidirectional", "derivatives-cleanup", "identities", "security")
    }
    pairs["soak"] = ["base"] + ["mix"] * 30 + ["base"]
    return pairs


def direct_counts(photos, directory, download, public):
    """只适用于固定 FC1 夹具。目录读取无字节消费。"""
    if any(type(n) is not int or n < 0 for n in (photos, directory, download, public)):
        raise ValueError("负载计数无效")
    return {
        "control": photos + directory + download,
        "session": photos + directory + download,
        "bff": 0,
        "gateway": 0,
        "batch": photos,
        "transfer": photos + download + public,
        "access": 3 * photos + 8 * directory + 13 * download,
    }


def plan(linked):
    return {
        "stability": list(map(asdict, stability(linked))),
        "main": list(map(asdict, matrix(linked))),
        "supplemental": [list(map(asdict, group)) for group in supplemental(linked)],
    }


if __name__ == "__main__":
    print(
        json.dumps(
            {
                "version": VERSION,
                "caches": CACHES,
                "fixed": plan(False),
                "linked": plan(True),
                "v5": special(),
            },
            separators=(",", ":"),
        )
    )
