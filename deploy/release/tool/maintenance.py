"""临时联网子进程，仅接触一个数据库或一组配置快照。"""
import json
import os
from pathlib import Path
import sys
from urllib.parse import parse_qs, urlsplit
from materials import read, need, Invalid, Unavailable, interpolate
from urllib.error import HTTPError, URLError
import pymysql
from database import Database
from nacos_client import Configs
import yaml


def run(req):
    sys.path.insert(0, "/release/services")
    from runtime_env import read_env, verify_iam

    cfg = Path("/cfg")
    service = req["service"]
    env = {**read_env(cfg / "runtime/common.env"), **read_env(cfg / f"runtime/{service}.env")}
    if req["kind"] == "db":
        # 复用实际配置导入顺序及 Spring 运行变量优先级；TLS 不得降级。
        if service == "iam":
            env["IAM_DATABASE"] = verify_iam(read_env(cfg / "compose.env"), env)
        database = {}
        if service == "audit":
            database = read(Path("/release/nacos/requirements.json"))["auditDatasource"]
            req["managedAuditUser"] = (cfg / "managed-audit-user").is_file()
        for item in req["imports"]:
            doc = yaml.safe_load((cfg / "nacos" / req["group"] / item).read_text())
            database.update(doc.get("spring", {}).get("datasource", {}))
        for key in ("username", "password", "url"):
            name = "SPRING_DATASOURCE_" + key.upper()
            env[name] = interpolate(env[name] if name in env else database[key], env)
        url = urlsplit(env["SPRING_DATASOURCE_URL"].removeprefix("jdbc:"))
        need(
            url.scheme == "mysql" and req["address"] == [url.hostname, url.port or 3306, url.path.strip("/")],
            "部署计划与生效 JDBC 目标不符",
        )
        options = parse_qs(url.query)
        mode = options.get("sslMode", [""])[0].upper()
        req["mysqlTls"] = (
            mode != "DISABLED" if mode else options.get("useSSL", ["true"])[0].lower() != "false"
        )
        worker = Database(req, env, Path("/release"))
        try:
            return worker.apply(req["approved"]) if req["apply"] else worker.plan()
        finally:
            worker.conn.close()
    worker = Configs(req, env)
    return worker.apply(req["approved"]) if req["apply"] else worker.plan()


if __name__ == "__main__":
    os.umask(0o077)
    try:
        print(json.dumps(dict(result=run(json.load(sys.stdin)))))
    except Exception as exc:
        # 驱动异常可能带 SQL、配置或密码，只输出脱敏类型及数值错误号。
        msg = str(exc) if isinstance(exc, Invalid) else type(exc).__name__
        if exc.args and isinstance(exc.args[0], int):
            msg += " " + str(exc.args[0])
        unavailable = isinstance(exc, (Unavailable, URLError, TimeoutError)) or (
            isinstance(exc, pymysql.MySQLError) and exc.args[0] in (1044, 1045, 1142, 1143, 2003, 2013)
        )
        print(json.dumps(dict(error=msg, unavailable=unavailable)))
