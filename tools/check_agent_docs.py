"""Check repository agent instructions with Python 3 and no extra packages."""

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SKILLS = ROOT / ".agents/skills"
LINK = re.compile(r"\[[^\]]*\]\(([^)]+)\)")
STALE = {
    r"L1\s*(?:→|->)\s*(?:刷新通知|refresh notif)": "刷新通知应在 L1 外层",
    r"com\.ingot\.framework\.commons\.model\.iam\.MemberStatus\b": "MemberStatus 已移入 IAM Provider",
    r"ingot-commons`? 的 `?MemberWorkbook": "工作簿模型已移入 IAM Provider",
}


def check():
    agents = ROOT / "AGENTS.md"
    routes = {Path(url.partition("#")[0]) for url in LINK.findall(agents.read_text(encoding="utf-8"))}
    for entry in sorted(SKILLS.glob("*/SKILL.md")):
        name = entry.parent.name
        source = entry.read_text(encoding="utf-8")
        header = re.match(r"---\n(.*?)\n---\n", source, re.S)
        if not header or not re.search(rf"^name: {re.escape(name)}$", header[1], re.M) or not re.search(
            r"^description:[ \t]+\S", header[1], re.M
        ):
            yield f"{entry.relative_to(ROOT)} 技能名须与目录一致，并提供描述"
        if entry.relative_to(ROOT) not in routes:
            yield f"AGENTS.md 缺少 {name} 入口"

    for path in [agents, *sorted(SKILLS.rglob("*.md"))]:
        source = path.read_text(encoding="utf-8")
        for number, line in enumerate(source.splitlines(), 1):
            location = f"{path.relative_to(ROOT)}:{number}"
            for url in LINK.findall(line):
                target = url.partition("#")[0]
                if target and not re.match(r"^[a-z]+:", target) and not (path.parent / target).exists():
                    yield f"{location} 链接目标不存在 {target}"
            for pattern, message in STALE.items():
                if re.search(pattern, line, re.I):
                    yield f"{location} {message}"
        for block in re.findall(r"```java\n(.*?)```", source, re.S):
            for example in block.split(".build()"):
                if ".resilientSingleKey(" in example and ".l2MultiKey(" in example:
                    yield f"{path.relative_to(ROOT)} 多键示例不能共享单键 LKG"


if __name__ == "__main__":
    errors = list(check())
    if errors:
        print("\n".join(errors), file=sys.stderr)
        sys.exit(1)
    print("后端 Agent 指引检查通过")
