"""读取已生成的运行文件和快照，判断空账本应执行的维护动作。秘密只写入调用方指定的 env 文件。"""
import json
import os
from pathlib import Path
import re
import sys

import yaml
from materials import Invalid, need

TABLES = (
    "auth_security_control",
    "auth_security_binding",
    "auth_security_context",
    "auth_security_session",
    "auth_security_token",
    "auth_security_operation",
    "auth_security_scope",
    "auth_security_outbox",
    "auth_security_signing_key",
)
PLACEHOLDER = "REPLACE_WITH_INITIALIZED_LEDGER_INCARNATION"


def actions_for(present, counts, mode):
    """空账本先初始化再提升。PREPARE 且没有其他行时只提升。REQUIRED 跳过。"""
    need(present, "Auth 账本表不存在。请先完成 auth 数据库初装")
    total = sum(counts.get(name, 0) for name in TABLES)
    control = counts.get(TABLES[0], 0)
    if total == 0:
        return ["initialize", "promote"]
    if control == 1 and mode == "PREPARE" and total == 1:
        return ["promote"]
    if control == 1 and mode == "REQUIRED":
        return []
    raise Invalid("账本已有无法自动接管的数据，已停止")


def environment(cfg):
    """从运行文件和快照组装账本进程环境。不打印秘密。"""
    common = parse_env(cfg / "runtime/common.env")
    auth = dict(common)
    auth.update(parse_env(cfg / "runtime/auth.env"))
    group = auth.get("NACOS_GROUP") or ""
    need(re.fullmatch(r"[A-Z0-9]+_GROUP", group), "缺少 NACOS_GROUP")
    document = yaml.safe_load((cfg / "nacos" / group / "in-service-auth.yml").read_text())
    ledger = document["ingot"]["security"]["ledger"]
    incarnation = str(ledger["incarnation"])
    need(incarnation != PLACEHOLDER and re.fullmatch(r"[A-Za-z0-9_-]{16,64}", incarnation), "账本实例仍未生成")
    database = yaml.safe_load((cfg / "nacos" / group / "in-database.yml").read_text())
    mode = auth.get("INGOT_SECURITY_LEDGER_STORAGE_MODE") or ledger.get("storage-mode") or database["ingot"]["security"]["ledger"]["storage-mode"]
    need(mode in ("standalone", "group-replication"), "请核对 storage-mode")
    keys = {version: secret(reference, auth) for version, reference in ledger["encryption-keys"].items()}
    need(str(ledger["current-key-id"]) in keys, "current-key-id 不在密钥环中")
    host = auth.get("MYSQL_HOST") or "localhost"
    port = auth.get("MYSQL_PORT") or "3306"
    name = auth.get("MYSQL_DATABASE") or "ingot_auth"
    user = auth.get("MYSQL_USERNAME") or ""
    password = auth.get("MYSQL_PASSWORD") or ""
    need(re.fullmatch(r"[A-Za-z0-9._-]{1,253}", host) and port.isdigit() and 0 < int(port) <= 65535, "MySQL 地址无效")
    need(re.fullmatch(r"[A-Za-z0-9_-]{1,64}", name) and user and password, "缺少 Auth 数据库账号")
    ssl = "true" if auth.get("MYSQL_SSL", "false").lower() == "true" else "false"
    url = (
        f"jdbc:mysql://{host}:{port}/{name}?characterEncoding=UTF-8&connectionTimeZone=UTC"
        f"&forceConnectionTimeZoneToSession=true&allowPublicKeyRetrieval=true&useSSL={ssl}"
    )
    values = {
        "LEDGER_STORAGE_MODE": mode,
        "LEDGER_JDBC_URL": url,
        "LEDGER_JDBC_USER": user,
        "LEDGER_JDBC_PASSWORD": password,
        "LEDGER_INCARNATION": incarnation,
        "LEDGER_CURRENT_KEY_ID": str(ledger["current-key-id"]),
        "LEDGER_ENCRYPTION_KEYS": json.dumps(keys, separators=(",", ":")),
        "LEDGER_INDEX_KEY": secret(str(ledger["index-key"]), auth),
    }
    need(all("\n" not in value and "\r" not in value for value in values.values()), "账本环境值含换行")
    return values


def counts(connection):
    import pymysql

    try:
        with connection.cursor() as cursor:
            cursor.execute(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = DATABASE()"
            )
            present = {row[0].lower() for row in cursor.fetchall()}
            if not set(TABLES) <= present:
                return False, {}, ""
            found = {}
            for name in TABLES:
                cursor.execute(f"SELECT COUNT(*) FROM `{name}`")
                found[name] = int(cursor.fetchone()[0])
            mode = ""
            if found[TABLES[0]]:
                cursor.execute("SELECT mode FROM auth_security_control")
                mode = cursor.fetchone()[0]
            return True, found, mode
    except pymysql.MySQLError as exc:
        raise Invalid("账本状态读取失败 (" + str(exc.args[0]) + ")") from None


def connect(env):
    import pymysql

    url = env["LEDGER_JDBC_URL"]
    matched = re.fullmatch(r"jdbc:mysql://([^:/]+):(\d+)/([^?]+)\?(.+)", url)
    need(matched is not None, "账本 JDBC 地址无效")
    host, port, database = matched.group(1), int(matched.group(2)), matched.group(3)
    ssl = "useSSL=true" in url
    return pymysql.connect(
        host=host,
        port=port,
        user=env["LEDGER_JDBC_USER"],
        password=env["LEDGER_JDBC_PASSWORD"],
        database=database,
        ssl={"check_hostname": True} if ssl else None,
        autocommit=True,
    )


def main(argv):
    cfg = Path("/cfg")
    env = environment(cfg)
    connection = connect(env)
    try:
        present, found, mode = counts(connection)
    finally:
        connection.close()
    chosen = actions_for(present, found, mode)
    path = Path(argv[1])
    path.write_text("".join(f"{name}={value}\n" for name, value in env.items()))
    os.chmod(path, 0o600)
    for action in chosen:
        print(action)


def parse_env(path):
    values = {}
    for line in path.read_text().splitlines():
        if not line or line.startswith("#") or "=" not in line:
            continue
        name, value = line.split("=", 1)
        values[name] = value
    return values


def secret(reference, env):
    need(reference.startswith("${") and reference.endswith("}"), "账本密钥引用无效")
    name = reference[2:-1]
    value = env.get(name) or ""
    need(value.strip() and "\n" not in value, "缺少账本密钥")
    return value


if __name__ == "__main__":
    try:
        main(sys.argv)
    except Invalid as exc:
        print("error " + str(exc))
        sys.exit(0)
    except Exception:
        print("error 账本维护失败，权威状态未改变")
        sys.exit(0)
