"""对一个已解析的 MySQL 物理库生成、执行和复验发布步骤。"""
import hashlib
import json
import re
from pathlib import Path

import bcrypt
import pymysql
from pymysql.constants import CLIENT
import yaml

from materials import Invalid, Unavailable, filehash, key, need, read

HISTORY = "ingot_schema_history"
DBS = {"audit", "auth", "iam", "member", "security", "file"}
BASELINE = "initial-v1"


def ident(name):
    need(re.fullmatch(r"[A-Za-z0-9_-]{1,64}", name), "数据源库名无效")
    return "`" + name + "`"


def shape(ddl):
    return hashlib.sha256(re.sub(r"\bAUTO_INCREMENT=\d+ ", "", ddl.strip()).encode()).hexdigest()


def credential(prefix, fallback):
    """仅接受一对同来源的凭据，覆盖项只由宿主机传递。"""
    import os

    name = os.environ.get(prefix + "_USERNAME")
    password = Path("/credential-" + prefix.lower())
    if name is None and not password.exists():
        return fallback
    need(name and password.is_file(), "维护账号必须成对配置")
    return name, password.read_text().removesuffix("\n").removesuffix("\r")


class MaintenanceConnection(pymysql.connections.Connection):
    def _request_authentication(self):
        # PyMySQL 可在服务器未声明 TLS 能力时继续认证。维护连接须在认证前确认能力。
        need(not self.ssl or self.server_capabilities & CLIENT.SSL, "数据源要求 TLS，服务器未提供 TLS")
        super()._request_authentication()


class Database:
    def __init__(self, req, env, root):
        self.req, self.root = req, root
        self.module = req["service"]
        self.audit_account = None
        if self.module == "audit" and req.get("managedAuditUser"):
            self.audit_account = (env["AUDIT_DATABASE_USER"], env["AUDIT_DATABASE_PASSWORD"])
        need(self.module in DBS, "未知受管业务库")
        host, port, self.name = req["address"]
        ident(self.name)
        self.contract = read(root / f"databases/contracts/{self.module}.json")
        self.manifest = read(root / "manifest.json")
        sequence = root / "databases/init/sequence.json"
        self.files = read(sequence)["databases"][self.module] if sequence.exists() else []
        self.baseline = (
            key([(n, self.manifest["files"][n]["sha256"]) for n in self.files]) if self.files else None
        )
        user, pw = credential(
            "DB",
            (
                env.get("SPRING_DATASOURCE_USERNAME", env.get("MYSQL_USERNAME")),
                env.get("SPRING_DATASOURCE_PASSWORD", env.get("MYSQL_PASSWORD")),
            ),
        )
        need(user and pw, "缺少数据库凭据")
        # 未配置证书材料的环境仅允许和运行配置一致的明文连接。
        ssl = req.get("mysqlTls", False)
        self.conn = MaintenanceConnection(
            host=host,
            port=port,
            user=user,
            password=pw,
            charset="utf8mb4",
            connect_timeout=6,
            read_timeout=120,
            write_timeout=120,
            autocommit=True,
            client_flag=CLIENT.MULTI_STATEMENTS,
            ssl_verify_cert=ssl,
            ssl_verify_identity=ssl,
            ssl={"check_hostname": True} if ssl else None,
        )
        self.cur = self.conn.cursor()
        self.query("SET time_zone = '+00:00'")
        server = self.query("SELECT @@server_uuid")[0][0]
        self.target = [host, port, self.name, server]
        grants = [v for v, in self.query("SHOW GRANTS")]
        # SHOW TABLES 对表级授权只展示可见对象，不能据此将库判空。
        for grant in grants:
            m = re.match(r"GRANT (.+?) ON (.+?)\.\* TO ", grant, re.I)
            if not m or not {"ALL PRIVILEGES", "SELECT"}.intersection(m[1].split(", ")):
                continue
            scope = m[2].strip("`").replace(r"\_", "_").replace(r"\%", "%")
            if scope in ("*", self.name):
                break
        else:
            raise Unavailable("需要可覆盖目标整库的读权限或 DBA 核验")

    def query(self, sql, args=None):
        self.cur.execute(sql, args)
        rows = self.cur.fetchall()
        while self.cur.nextset():
            pass
        return rows

    def select(self):
        try:
            self.conn.select_db(self.name)
        except pymysql.MySQLError as exc:
            if exc.args[0] == 1049:
                return False
            raise
        return True

    def snapshots(self):
        tables = {t for (t,) in self.query("SHOW TABLES")}
        if HISTORY in tables:
            need(
                shape(self.query("SHOW CREATE TABLE ingot_schema_history")[0][1]) == self.contract["history"],
                "库内历史表结构不匹配",
            )
        expected = set(self.contract["base"])
        for migration in self.contract["migrations"].values():
            expected.update(migration["after"])
        live = {
            t: shape(self.query("SHOW CREATE TABLE " + ident(t))[0][1]) for t in sorted(tables & expected)
        }
        return tables, live

    def registrations(self):
        apps = yaml.safe_load(Path("/bff-apps").read_text())["ingot"]["bff"]["apps"]
        result = {}
        for app in apps:
            side = app["domain"].lower()
            if side not in ("platform", "tenant"):
                continue
            need(side not in result, "重复的 OAuth 客户端域")
            result[side] = (app["oauth-client-id"], app["oauth-redirect-uri"], app["oauth-scope"])
        need(set(result) == {"platform", "tenant"}, "缺少双端 OAuth 注册")
        return result

    def seeds(self, initial=False):
        if self.module == "auth":
            for client, uri, scope in self.registrations().values():
                rows = self.query(
                    "SELECT redirect_uris,scopes,client_secret,client_authentication_methods,authorization_grant_types,client_settings FROM oauth2_registered_client WHERE client_id=%s AND deleted_at IS NULL",
                    (client,),
                )
                need(
                    len(rows) == 1
                    and uri in rows[0][0].split(",")
                    and scope in rows[0][1].split(",")
                    and rows[0][2] is None
                    and "none" in rows[0][3].split(",")
                    and "authorization_code" in rows[0][4].split(",")
                    and json.loads(rows[0][5]).get("settings.client.require-proof-key") is True,
                    "OAuth 注册与目标入口不匹配",
                )
        elif self.module == "iam":
            rows = self.query(
                """SELECT a.must_change_password FROM iam_account a
                JOIN iam_platform_member m ON m.account_id=a.id
                JOIN iam_role_assignment ra ON ra.platform_member_id=m.id
                JOIN iam_role_revision rev ON rev.id=ra.revision_id
                JOIN iam_role_definition role ON role.id=rev.role_id
                WHERE a.id=900001 AND role.domain='PLATFORM' AND role.code='role_admin'"""
            )
            need(rows and (not initial or rows[0][0] == 1), "IAM 初始平台账号或角色种子未核实")
            need(
                self.query("SELECT COUNT(*) FROM iam_application WHERE baseline=1")[0][0] > 0, "IAM 应用目录种子缺失"
            )
        elif self.module == "member":
            need(
                self.query("SELECT COUNT(*) FROM member_role WHERE code='role_member_user' AND built_in=1")[
                    0
                ][0]
                == 1,
                "Member 内置角色缺失",
            )
        elif self.module == "file":
            self.query("SELECT upload_id, state FROM file_upload LIMIT 0")
            self.query("SELECT ref_id, generation FROM file_reference LIMIT 0")
        elif self.module == "security":
            for table in (
                "credential_policy_config",
                "gateway_endpoint_group",
                "gateway_rate_limit_rule",
                "gateway_violation_escalation",
                "login_failure_protection_policy",
                "security_challenge_policy",
                "session_concurrency_policy",
                "account_lockout_policy_config",
            ):
                need(
                    self.query("SELECT EXISTS(SELECT 1 FROM " + ident(table) + ")")[0][0],
                    "Security 正式策略缺失 " + table,
                )

    def shared_install(self, tables, live):
        if self.module == "audit" or not (self.req["fresh"] and self.files and HISTORY in tables):
            return False
        # 只允许同一初装记录已经核验的兄弟模块占用此新库。
        rows = self.query("SELECT DISTINCT module,deployment,status FROM ingot_schema_history")
        if not rows or any(
            module == self.module or deployment != self.req["record"] or state != "verified"
            for module, deployment, state in rows
        ):
            return False
        known = {}
        for module, _, _ in rows:
            need(module in DBS and module != "audit", "共享库存在未知模块或独立审计库")
            contract = read(self.root / f"databases/contracts/{module}.json")
            objects = contract["base"].copy()
            for m in contract["migrations"].values():
                objects.update(m["after"])
            known.update(objects)
        return (
            tables == set(known) | {HISTORY}
            and all(self.contract["base"].get(t) == h == known.get(t) for t, h in live.items())
            and all(shape(self.query("SHOW CREATE TABLE " + ident(t))[0][1]) == h for t, h in known.items())
        )

    def plan(self):
        exists = self.select()
        tables, live = self.snapshots() if exists else (set(), {})
        rows = (
            self.query(
                "SELECT step_id,script_sha,status FROM ingot_schema_history WHERE module=%s ORDER BY attempt",
                (self.module,),
            )
            if HISTORY in tables
            else []
        )
        expected = self.contract["base"].copy()
        migrations = self.contract["migrations"]
        scripts = {n: self.root / "databases/migrations" / self.module / "migrations" / n for n in migrations}
        digests = {n: filehash(f) for n, f in scripts.items()}
        need(all(digests[n] == migrations[n]["sha256"] for n in migrations), "迁移文件摘要不一致")
        if not self.baseline:
            self.baseline = self.req.get("baseline") or next(
                (h for n, h, st in rows if n == BASELINE and st == "verified"), None
            )
        digests[BASELINE] = self.baseline
        for n, h, st in rows:
            need(digests.get(n) == h, "未知库内历史或同号异文 " + n)
        completed = {n for n, h, st in rows if st == "verified"}
        started = {n for n, h, st in rows if st != "verified"} - completed
        steps = []
        shared = not rows and self.shared_install(tables, live)
        if not tables or tables == {HISTORY} and not rows or shared:
            need(self.req["fresh"] and self.files and self.baseline, "已有部署不能在空库执行初装")
            need(
                shared
                or not tables
                or HISTORY not in tables
                or not self.query("SELECT 1 FROM ingot_schema_history LIMIT 1"),
                "空库与历史冲突",
            )
            steps.append([BASELINE, "initialize", self.baseline])
            steps.extend([n, "migrate", digests[n]] for n in migrations)
        else:
            # 仅对整个阶段结构完全一致时接受基线。兼容 IAM 039 前的正式库。
            variants = [expected.copy()]
            if self.module == "iam":
                variants[0].pop("iam_security_mutation", None)
            for n, m in migrations.items():
                expected.update(m["after"])
                variants.append(expected.copy())
            covered = max((i for i, v in enumerate(variants) if v == live), default=-1)
            need(covered >= 0, "数据库结构不属于完整基线或迁移阶段，请核对部分 DDL")
            self.seeds()
            need(self.baseline, "缺少基线来源记录")
            present = {BASELINE, *list(migrations)[:covered]}
            need(not (completed - present), "库内成功记录与实际结构冲突")
            need(not (started - present), "未完成步骤须由 DBA 核对并修复，禁止自动重放")
            for n in [BASELINE, *migrations]:
                if n not in completed:
                    steps.append([n, "register" if n in present else "migrate", digests[n]])
        # 已有历史只能为同一部署的中断续办提供初装证明。
        installed_here = bool(rows) and self.req.get("fresh") and bool(self.query(
            "SELECT 1 FROM ingot_schema_history WHERE module=%s AND step_id=%s "
            "AND deployment=%s AND source='initialize' AND status='verified' LIMIT 1",
            (self.module, BASELINE, self.req["record"]),
        ))
        return dict(
            target=self.target,
            exists=exists,
            installedHere=installed_here,
            inventory=key([sorted(tables), sorted(live.items())]),
            steps=steps,
            baseline=self.baseline,
        )

    def initialize(self):
        if self.module == "iam":
            credential_file = Path("/initial-password")
            need(credential_file.is_file(), "需要 INITIAL_PLATFORM_PASSWORD_FILE")
            pw = credential_file.read_bytes().removesuffix(b"\n").removesuffix(b"\r")
            need(0 < len(pw) <= 72 and b"\n" not in pw and b"\r" not in pw, "初始口令需要单行且符合 BCrypt 字节长度")
            self.query(
                "SET @ingot_platform_hash=%s", ("{bcrypt}" + bcrypt.hashpw(pw, bcrypt.gensalt()).decode(),)
            )
        if self.module == "auth":
            for side, values in self.registrations().items():
                self.query(
                    f"SET @ingot_{side}_client=%s,@ingot_{side}_redirect=%s,@ingot_{side}_scope=%s", values
                )
        for n in self.files:
            sql = (self.root / n).read_text()
            # 同批共享库中的框架表已按完整指纹比对。新建模块后再核对全部表。
            sql = re.sub(r"(?im)^CREATE TABLE (?!IF NOT EXISTS )", "CREATE TABLE IF NOT EXISTS ", sql)
            self.query(sql)
        _, actual = self.snapshots()
        need(actual == self.contract["base"], "初装结构与权威结构不同")
        self.seeds(initial=True)
        if self.module == "audit" and self.audit_account:
            # 仅初装新库时为受保护快照中自动生成的随机账号授权。冲突时停止，不接管已有账号。
            user, password = self.audit_account
            need(re.fullmatch(r"ingot_audit_[a-f0-9]{16}", user), "托管审计账号名称不符")
            self.query("CREATE USER %s@%s IDENTIFIED BY %s", (user, "%", password))
            self.query("GRANT SELECT, INSERT, UPDATE, DELETE ON " + ident(self.name) + ".audit_event TO %s@%s",
                       (user, "%"))

    def apply(self, approved):
        lock = "ingot-db-" + key(self.name.lower())[:48]
        need(self.query("SELECT GET_LOCK(%s,0)", (lock,))[0][0] == 1, "物理库正在维护")
        live = self.plan()
        need(live["target"] == approved["target"], "数据库物理目标已变化")
        if not live["steps"]:
            return live
        need(live == approved, "数据库现场变化，请重新生成计划")
        if any(s[1] == "initialize" for s in live["steps"]):
            if self.module == "iam":
                need(Path("/initial-password").is_file(), "需要每实例一次性平台口令")
            if not live["exists"]:
                self.query(
                    "CREATE DATABASE "
                    + ident(self.name)
                    + " CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci"
                )
                self.conn.select_db(self.name)
        if not self.query("SHOW TABLES LIKE 'ingot\\_schema\\_history'"):
            self.query((self.root / "databases/history.sql").read_text())
        for step, action, digest in live["steps"]:
            self.query(
                """INSERT INTO ingot_schema_history
                (module,step_id,script_sha,deployment,plan_id,authorization,source,status,started_at)
                VALUES (%s,%s,%s,%s,%s,%s,%s,'running',UTC_TIMESTAMP(6))""",
                (
                    self.module,
                    step,
                    digest,
                    self.req["record"],
                    self.req["plan"],
                    self.req["authorization"],
                    action,
                ),
            )
            attempt = self.cur.lastrowid
            try:
                if action == "initialize":
                    self.initialize()
                if action == "migrate":
                    m = self.contract["migrations"][step]
                    _, before = self.snapshots()
                    if not all(before.get(t) == h for t, h in m["after"].items()):
                        need(all(before.get(t) == h for t, h in m["before"].items()), "增量前置结构不匹配")
                        self.query(
                            (
                                self.root / "databases/migrations" / self.module / "migrations" / step
                            ).read_text()
                        )
                    _, after = self.snapshots()
                    need(all(after.get(t) == h for t, h in m["after"].items()), "增量执行后结构不匹配")
                self.query(
                    "UPDATE ingot_schema_history SET status='verified',verification='structure-and-seeds',completed_at=UTC_TIMESTAMP(6) WHERE attempt=%s",
                    (attempt,),
                )
            except Exception:
                self.conn.rollback()
                self.query(
                    "UPDATE ingot_schema_history SET status='unknown',verification='requires-review',completed_at=UTC_TIMESTAMP(6) WHERE attempt=%s",
                    (attempt,),
                )
                raise
        return self.plan()
