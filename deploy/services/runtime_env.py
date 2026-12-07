"""Literal environment files and directory selection shared by deployment and preflight."""
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile

SERVICES = ("auth", "bff", "gateway", "iam", "member", "security")
DIRECTORY = "INGOT_SERVICE_ENV_DIR"
HERE = Path(__file__).resolve().parent


class Problem(ValueError):
    """Only use safe names and corrective instructions in these messages."""


def require(condition, message):
    if not condition:
        raise Problem(message)


def parse_env(text, source):
    values = {}
    for number, line in enumerate(text.split("\n"), 1):
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        match = re.fullmatch(r"(?:export\s+)?([A-Za-z_][A-Za-z0-9_]*)=(.*)", line)
        require(match, f"{source}:{number} 请使用 NAME=value")
        name, value = match[1], match[2].strip()
        require(name not in values, f"{source}:{number} {name} 重复，请合并")
        if value.startswith(("'", '"')):
            require(len(value) >= 2 and value[-1] == value[0], f"{source}:{number} {name} 引号不完整")
            quote, value = value[0], value[1:-1]
            value = value.replace("\\" + quote, quote)
        require(all(c.isprintable() for c in value), f"{source}:{number} {name} 只支持单行可打印值")
        values[name] = value
    return values


def read_env(path):
    return parse_env(path.read_text(encoding="utf-8"), path)


def encode_env(values):
    lines = []
    for name, value in sorted(values.items()):
        require(value == value.strip() and not value.endswith("\\") and "\\'" not in value
                and all(c.isprintable() for c in value),
                f"{name} 无法无损传递，请去除首尾空白、结尾反斜杠或反斜杠紧邻单引号")
        if not re.fullmatch(r"[\w./,:@+=-]*", value):
            value = "'" + value.replace("'", "\\'") + "'"
        lines.append(name + "=" + value + "\n")
    return "".join(lines)


def interpolation(compose):
    values = read_env(compose) if compose and compose.exists() else {}
    for name in (DIRECTORY, "IAM_DATABASE"):
        if name in os.environ:
            require(not values.get(name) or values[name] == os.environ[name],
                    f"{name} 在 Shell 与编排文件中冲突，请统一")
            values[name] = os.environ[name]
    return values


def runtime_dir(values, explicit=None, base=HERE):
    if DIRECTORY in values:
        selected = Path(values[DIRECTORY])
        require(selected.is_absolute(), f"{DIRECTORY} 必须是非空绝对路径")
        require(explicit is None or explicit.resolve() == selected.resolve(), f"{DIRECTORY} 与 --env-dir 冲突")
    else:
        selected = explicit if explicit is not None else base / "services-env"
    require(selected.is_dir(), f"运行目录不存在 {selected}，请检查 {DIRECTORY}")
    require(not (selected.resolve().parent / ".pending.json").exists(), "运行文件写入未完成，请先恢复并检查")
    return selected.resolve()


def verify_iam(interpolated, runtime):
    db = interpolated.get("IAM_DATABASE", "")
    require(db and re.fullmatch(r"[A-Za-z0-9_-]+", db), "请在编排 .env 或 Shell 显式核实 IAM_DATABASE")
    require("IAM_DATABASE" not in runtime or runtime["IAM_DATABASE"] == db, "IAM_DATABASE 与运行文件冲突")
    return db


def docker(args):
    """Stack reads raw env_file lines. Decode Compose quoting privately for this invocation."""
    if args[0] == "check":
        template = Path(args[1]).resolve()
    else:
        index = args.index("-c" if args[0] == "stack" else "-f") + 1
        template = Path(args[index]).resolve()
        args[index] = str(template)
    require(template.is_file(), f"找不到编排文件 {template}")
    values = interpolation(template.parent / ".env")
    folder = runtime_dir(values, base=template.parent)
    files = {name: read_env(folder / (name + ".env")) for name in ("common", *SERVICES)}
    verify_iam(values, {**files["common"], **files["iam"]})
    if args[0] == "check":
        return 0
    env = dict(os.environ)
    # Export only actual interpolation names. Never execute .env or let it select executables.
    for name in re.findall(r"\$\{([A-Z][A-Z0-9_]*)", template.read_text()):
        if name in values:
            env.setdefault(name, values[name])
    env[DIRECTORY] = str(folder)
    if args[0] == "compose":
        return subprocess.call(["docker", *args], env=env, cwd=template.parent)
    with tempfile.TemporaryDirectory(prefix="ingot-stack-") as scratch:
        for name, data in files.items():
            path = Path(scratch) / (name + ".env")
            with path.open("x") as stream:
                os.fchmod(stream.fileno(), 0o600)
                for key, value in data.items():
                    require(value == value.strip(), f"{key} 有首尾空白，Swarm 无法无损传递")
                    stream.write(f"{key}={value}\n")
        env[DIRECTORY] = scratch
        return subprocess.call(["docker", *args], env=env, cwd=template.parent)


if __name__ == "__main__":
    try:
        sys.exit(docker(sys.argv[1:]))
    except Problem as exc:
        sys.exit(str(exc))
    except (ValueError, OSError, IndexError):
        sys.exit("请核对编排文件、七个运行文件和 Docker 命令")
