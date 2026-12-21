"""B 的增强版可独立放置 IAM 文件授权实例。保留 A 的独立映射。"""

import argparse
import json
from pathlib import Path

from affinity import validate_layout
from direct_slo import require
from isolation import sample_services, verify_services


def assignments(layout, deployment, *, iam_file=False, auth_file=False):
    require(
        type(auth_file) is bool and (not auth_file or iam_file),
        "Auth 专池诊断需同时启用 IAM 专池",
    )
    require(
        type(iam_file) is bool and (not iam_file or deployment == "enhanced"),
        "仅增强版支持 IAM 专池采样",
    )
    require(deployment in ("standard", "enhanced"), "本机清单仅含标准和增强版")
    validate_layout(layout)
    cpus = {name: sorted(ids) for name, ids in layout.items()}
    result = {name: cpus["business"] for name in ("auth", "iam", "member", "gateway", "security", "bff")}
    result.update(
        file=cpus["files"],
        edge=cpus["files"],
        minio=cpus["storage"],
        redis=cpus["authority"],
        mysql=cpus["authority"],
        bg=cpus["background"],
        load=sorted(cpus["businessLoad"] + cpus["fileLoad"]),
    )
    if iam_file:
        result["iam-file"] = cpus["files"]
    if auth_file:
        result["auth-file"] = cpus["files"]
    if deployment == "enhanced":
        result["filedb"] = cpus["filedb"]
    else:
        result["mysql"] = sorted(cpus["authority"] + cpus["filedb"])
    return result


def verify(before, after, windows, deployment):
    split = before.get("iamFile", False)
    auth = before.get("authFile", False)
    expected = assignments(before["topology"], deployment, iam_file=split, auth_file=auth)
    require(
        after.get("authFile", False) is auth and all(row.get("authFile", False) is auth for row in windows),
        "Auth 放置与窗口不一致",
    )
    if auth:
        require(
            len({before["services"][n]["instance"] for n in ("iam", "iam-file", "auth", "auth-file")}) == 4,
            "Auth/IAM 实例重复",
        )
    require(
        after.get("iamFile", False) is split and all(row.get("iamFile", False) is split for row in windows),
        "IAM 放置与窗口不一致",
    )
    if split:
        require(
            before["services"]["iam-file"]["instance"] != before["services"]["iam"]["instance"],
            "IAM 实例重复",
        )
    require(
        windows and before["deployment"] == deployment == after["deployment"],
        "部署规格发生变化",
    )
    previous = before["time"]
    for row in windows:
        start, end = row["window"]
        require(previous <= start < end <= after["time"], "采样窗口倒置、缺失或重叠")
        previous = end
    verify_services(before, after, windows, expected)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("prefix")
    parser.add_argument("manifest", type=Path)
    args = parser.parse_args()
    config = json.loads(args.manifest.read_text())
    layout = config["topology"]
    deployment = config["deployment"]
    split = config.get("iamFile", False)
    auth = config.get("authFile", False)
    captured = sample_services(
        args.prefix,
        layout,
        assignments(layout, deployment, iam_file=split, auth_file=auth),
    )
    if auth:
        captured["authFile"] = True
    if split:
        captured["iamFile"] = True
    print(json.dumps(dict(captured, deployment=deployment)))
