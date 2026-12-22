"""对已解包的全量交付物运行真实 MySQL 纳管、重试及共同物理库回归。"""
import argparse
import hashlib
import json
from pathlib import Path
import secrets
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "tools/iam"))
from isolated_mysql import IsolatedMysql


def exercise(pkg, mysql, platform, private):
    manifest = json.loads((pkg / "manifest.json").read_text())
    tool = next(r["imageId"] for r in manifest["tools"] if r["platform"] == platform)
    assert manifest["phase"] == "P5" and manifest["scope"] == "full"
    # 使用包内真实驱动确认 SSL 协商失败发生在发送认证数据之前。
    tls_probe = """
import sys
from unittest.mock import patch
sys.path.insert(0,"/opt/ingot")
from database import Invalid, MaintenanceConnection
conn=object.__new__(MaintenanceConnection)
conn.ssl=True
conn.server_capabilities=0
with patch("pymysql.connections.Connection._request_authentication") as auth:
    try: conn._request_authentication()
    except Invalid: pass
    else: raise AssertionError("unexpected authentication without TLS")
    auth.assert_not_called()
"""
    subprocess.run(
        [
            "docker",
            "run",
            "--rm",
            "--network",
            "none",
            "--pull=never",
            "--read-only",
            "--user",
            "65532:65532",
            "--entrypoint",
            "python3",
            tool,
            "-B",
            "-c",
            tls_probe,
        ],
        check=True,
    )
    db = "regression_shared"
    password = secrets.token_hex(24)
    mysql.sql(f"CREATE USER 'fixture'@'%' IDENTIFIED BY '{password}'; GRANT ALL ON *.* TO 'fixture'@'%'")
    runtime = private / "runtime"
    runtime.mkdir()
    (private / "compose.env").write_text(f"IAM_DATABASE={db}\n")
    (runtime / "common.env").write_text("")
    for module in ("auth", "member", "iam", "security", "file"):
        (runtime / f"{module}.env").write_text("")
    (private / "platform-password").write_text(secrets.token_urlsafe(30))
    group = private / "nacos/TEST_GROUP"
    group.mkdir(parents=True)
    (group / "in-database.yml").write_text(
        json.dumps(
            {
                "spring": {
                    "datasource": {
                        "url": f"jdbc:mysql://127.0.0.1:3306/{db}?useSSL=false",
                        "username": "fixture",
                        "password": password,
                    }
                }
            }
        )
    )
    apps = [
        {
            "domain": side,
            "oauth-client-id": "fixture-" + side,
            "oauth-redirect-uri": "https://" + side + ".test/cb",
            "oauth-scope": "system",
        }
        for side in ("platform", "tenant")
    ]
    (private / "apps.yml").write_text(json.dumps({"ingot": {"bff": {"apps": apps}}}))

    def worker(module, approved=None):
        req = dict(
            kind="db",
            service=module,
            imports=["in-database.yml"],
            group="TEST_GROUP",
            fresh=True,
            record="fixture",
            address=["127.0.0.1", 3306, db],
            apply=approved is not None,
            approved=approved,
            plan="local-integration",
            authorization="disposable-mysql",
        )
        args = [
            "docker",
            "run",
            "--rm",
            "-i",
            "--pull=never",
            "--network",
            "container:" + mysql.container,
            "--read-only",
            "--cap-drop",
            "ALL",
            "--security-opt",
            "no-new-privileges",
            "-v",
            f"{pkg}:/release:ro",
            "-v",
            f"{private}:/cfg:ro",
            "-v",
            f"{private}/platform-password:/initial-password:ro",
            "-v",
            f"{private}/apps.yml:/bff-apps:ro",
            "--entrypoint",
            "python3",
            tool,
            "-B",
            "/opt/ingot/maintenance.py",
        ]
        result = subprocess.run(
            args, input=json.dumps(req), capture_output=True, text=True, check=True, timeout=120
        )
        return json.loads(result.stdout)

    lock = "ingot-db-" + hashlib.sha256(json.dumps(db.lower()).encode()).hexdigest()[:48]
    first = worker("auth")["result"]
    with subprocess.Popen(
        ["docker", "exec", "-i", mysql.container, "mysql", "-uroot", "--batch",
         "--skip-column-names", "--unbuffered"],
        stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True,
    ) as competing:
        try:
            competing.stdin.write(f"SELECT GET_LOCK('{lock}',0);\n")
            competing.stdin.flush()
            assert competing.stdout.readline().strip() == "1"
            assert "物理库正在维护" in worker("auth", first)["error"]
            assert not worker("auth")["result"]["exists"]
        finally:
            competing.stdin.close()
            competing.wait(timeout=15)
    print("PASS competing physical database lock prevents writes before schema creation")
    for module in ("auth", "iam", "member", "security", "file"):
        plan = worker(module)["result"]
        assert plan["steps"][0][1] == "initialize"
        assert worker(module, plan)["result"]["steps"] == []
        assert worker(module)["result"]["steps"] == []
    assert mysql.sql("SELECT COUNT(*) FROM ingot_schema_history WHERE status='verified'", db).strip() == "10"
    print("PASS five modules in one database; ten verified steps; repeat with no writes")
    step = "002_security_ledger_retention_indexes.sql"
    digest = mysql.sql(f"SELECT script_sha FROM ingot_schema_history WHERE step_id='{step}'", db).strip()
    mysql.sql(f"UPDATE ingot_schema_history SET script_sha=REPEAT('1',64) WHERE step_id='{step}'", db)
    assert "同号异文" in worker("auth")["error"]
    mysql.sql(
        f"UPDATE ingot_schema_history SET script_sha='{digest}',status='unknown' WHERE step_id='{step}'", db
    )
    mysql.sql("ALTER TABLE auth_security_binding DROP INDEX ix_binding_retention", db)
    assert "部分 DDL" in worker("auth")["error"]
    mysql.sql(
        "ALTER TABLE auth_security_binding ADD INDEX ix_binding_retention(authority_incarnation,expires_at,id)",
        db,
    )
    recovered = worker("auth")["result"]
    assert recovered["steps"] == [[step, "register", digest]]
    assert worker("auth", recovered)["result"]["steps"] == []
    assert mysql.sql("SELECT COUNT(*) FROM ingot_schema_history WHERE status='unknown'", db).strip() == "1"
    print("PASS changed digest and partial DDL blocked; DBA repair verified with previous attempt retained")


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("package", type=Path)
    p.add_argument("--mysql-image", default="mysql:8.4")
    p.add_argument("--platform", required=True, choices=["linux/amd64", "linux/arm64"])
    args = p.parse_args()
    with IsolatedMysql(args.mysql_image) as mysql, tempfile.TemporaryDirectory() as folder:
        exercise(args.package.resolve(), mysql, args.platform, Path(folder).resolve())
