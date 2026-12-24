"""Literal environment files and directory selection shared by deployment and preflight."""
from contextlib import contextmanager
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile

SERVICES = ("auth", "bff", "gateway", "iam", "member", "security", "file")
ALL_SERVICES = (*SERVICES, "audit")
DEFAULT_AUDIT_MODE = "LOCAL"
AUDIT_MODES = {DEFAULT_AUDIT_MODE: SERVICES, "OFF": SERVICES, "CENTRAL": ALL_SERVICES}
AUDIT_MODE_REFERENCE = "${AUDIT_MODE:" + DEFAULT_AUDIT_MODE + "}"
DIRECTORY = "INGOT_SERVICE_ENV_DIR"
HERE = Path(__file__).resolve().parent
MEMORY_RESERVATION = re.compile(r"\$\{(([A-Z][A-Z_0-9]*_MEMORY)_RESERVATION):-([^{}]+)\}")


class Problem(ValueError):
    """Only use safe names and corrective instructions in these messages."""


def require(condition, message):
    if not condition:
        raise Problem(message)


def services_for_mode(mode):
    """环境预检、直部署和文件隔离拓扑共用相同的完整服务范围。"""
    require(isinstance(mode, str) and mode in AUDIT_MODES, "AUDIT_MODE 仅支持 OFF、LOCAL、CENTRAL")
    return AUDIT_MODES[mode]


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
    for name in (DIRECTORY, "IAM_DATABASE", "INGOT_FIELD_KEY_DIR"):
        if name in os.environ:
            require(not values.get(name) or values[name] == os.environ[name],
                    f"{name} 在 Shell 与编排文件中冲突，请统一")
            values[name] = os.environ[name]
    if "INGOT_FIELD_KEY_DIR" in values:
        directory = values["INGOT_FIELD_KEY_DIR"]
        require(re.fullmatch(r"(/[A-Za-z0-9_.-]+)+", directory) and not {".", ".."}.intersection(directory.split("/")),
                "INGOT_FIELD_KEY_DIR 必须是目标节点的规范绝对路径")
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


def memory_bytes(value):
    match = re.fullmatch(r"(\+?(?:\d+(?:\.\d*)?|\.\d+)(?:e[+-]?\d+)?)\s*([kmgtp]?)(?:i?b)?", value, re.IGNORECASE)
    if match is None:
        return None
    amount, unit = match.groups()
    power = " kmgtp".index(unit.lower() or " ")
    size = float(amount) * 1024 ** power
    return int(size) if size < (1 << 63) else None


def bound_stack_reservations(env, template):
    for reservation, limit, default in MEMORY_RESERVATION.findall(template):
        reservation_bytes = memory_bytes(env.get(reservation) or default)
        limit_bytes = memory_bytes(env.get(limit, ""))
        if limit_bytes and reservation_bytes is not None and reservation_bytes > limit_bytes:
            env[reservation] = env[limit]


@contextmanager
def deployment_env(template, mode):
    """Use a single private snapshot for both Swarm validation and submission."""
    require(template.is_file(), f"找不到编排文件 {template}")
    values = interpolation(template.parent / ".env")
    folder = runtime_dir(values, base=template.parent)
    text = template.read_text()
    selected = [s for s in ALL_SERVICES if re.search(r'["\s]ingot-' + s + r'"?\s*:', text)]
    files = {name: read_env(folder / (name + ".env")) for name in ("common", *(selected or SERVICES))}
    audit_mode = files["common"].get("AUDIT_MODE", DEFAULT_AUDIT_MODE)
    enabled = services_for_mode(audit_mode)
    require(all(env.get("AUDIT_MODE", audit_mode) == audit_mode and "INGOT_AUDIT_MODE" not in env
                for env in files.values()), "审计模式只能通过公共 AUDIT_MODE 配置")
    manifest = template.parent.parent / "manifest.json"
    if manifest.is_file():
        release = json.loads(manifest.read_text())
        require(audit_mode == release.get("auditMode", DEFAULT_AUDIT_MODE) and set(selected) <= set(enabled) and
                set(selected) == {row["service"] for row in release["services"]},
                "交付清单与编排或运行配置不符")
    elif "audit" in selected or set(SERVICES).issubset(selected):
        require(set(selected) == set(enabled), "请使用与 AUDIT_MODE 匹配的交付编排")
    if "iam" in files:
        verify_iam(values, {**files["common"], **files["iam"]})
    if mode == "check":
        yield None, None
        return
    env = dict(os.environ)
    # Export only actual interpolation names. Never execute .env or let it select executables.
    for name in re.findall(r"\$\{([A-Z][A-Z0-9_]*)", text):
        if name in values:
            if mode == "stack" and name.startswith("DOCKER_") and name != "DOCKER_VOLUME":
                require(name in os.environ, "Swarm 的 Docker 连接选项必须来自调用环境，不能由 .env 选择")
            env.setdefault(name, values[name])
    env[DIRECTORY] = str(folder)
    if mode == "compose":
        yield env, text
        return
    bound_stack_reservations(env, text)
    with tempfile.TemporaryDirectory(prefix="ingot-stack-") as scratch:
        for name, data in files.items():
            path = Path(scratch) / (name + ".env")
            with path.open("x") as stream:
                os.fchmod(stream.fileno(), 0o600)
                for key, value in data.items():
                    require(value == value.strip(), f"{key} 有首尾空白，Swarm 无法无损传递")
                    stream.write(f"{key}={value}\n")
        env[DIRECTORY] = scratch
        yield env, text


def docker(args):
    if args[0] == "check":
        template = Path(args[1]).resolve()
    else:
        require(args[0] == "compose" or args[:2] == ["stack", "config"],
                "请通过 swarm-deploy.sh 部署 Swarm 服务")
        index = args.index("-c" if args[0] == "stack" else "-f") + 1
        template = Path(args[index]).resolve()
        args[index] = str(template)
    with deployment_env(template, args[0]) as (env, _):
        if args[0] == "check":
            return 0
        return subprocess.call(["docker", *args], env=env, cwd=template.parent)


if __name__ == "__main__":
    try:
        sys.exit(docker(sys.argv[1:]))
    except Problem as exc:
        sys.exit(str(exc))
    except (ValueError, OSError, IndexError):
        sys.exit("请核对编排文件、七个运行文件和 Docker 命令")
