"""模拟制品只参与 Compose 展开，不启动服务。"""

import hashlib
import io
import json
import os
import shutil
import subprocess
import tempfile
import unittest
import zipfile
from copy import deepcopy
from pathlib import Path
from unittest.mock import patch

import file_topology as fc
import yaml
from preflight import file_issues, required_names


def fixture(layout, group="DEV_GROUP", mode="LOCAL"):
    data = {
        "layout": layout,
        "group": group,
        "admissionPoints": 1,
        "fileReplicas": 1 if layout == "standard" else 2,
        "mysql": 151,
        "mysqlOther": 8,
        "redis": 100,
        "redisOther": 38,
        "heapMiB": 640,
        "memoryMiB": 1536,
        "images": {s: f"lab.invalid/ingot/{s}@sha256:" + "a" * 64 for s in fc.SERVICES},
        "pools": {
            "auth": 36,
            "iam": 16,
            "member": 12,
            "security": 12,
            "gateway": 12,
            "bff": 12,
            "file": 12,
        },
        "slots": {
            "auth": {
                "requests": [38, 32, 4, 2],
                "jdbc": [42, 32, 4, 2],
                "redis": [18, 12, 4, 2],
            },
            "iam": {
                "requests": [30, 24, 4, 2],
                "jdbc": [22, 12, 4, 2],
                "redis": [18, 12, 4, 2],
            },
            "member": {
                "requests": [18, 12, 4, 2],
                "jdbc": [18, 8, 4, 2],
                "redis": [18, 12, 4, 2],
            },
        },
    }
    if mode == "CENTRAL":
        data["images"]["audit"] = "lab.invalid/ingot/audit@sha256:" + "b" * 64
        data["pools"]["audit"] = 8
    if layout != "standard":
        data.update(fileMysql=50, fileMysqlOther=8)
    if layout == "enhanced":
        data.update(businessCpus="0,1,2,3", fileCpus="4,5")
    return data


class TopologyTest(unittest.TestCase):
    def test_audit_budget_and_full_package(self):
        for layout in ("standard", "enhanced", "independent"):
            base = fc.budget(fixture(layout))[1]
            plan = fixture(layout, mode="CENTRAL")
            self.assertEqual(fc.budget(plan)[1], dict(base, mysql=base["mysql"] + 8))
            with self.assertRaisesRegex(ValueError, "共享 MySQL"):
                fc.budget(dict(plan, mysql=base["mysql"] + 7))
            del plan["pools"]["audit"]
            with self.assertRaisesRegex(ValueError, "连接池"):
                fc.budget(plan)

        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            work = root / "services"
            work.mkdir()
            compose = "docker-compose.standalone.yml"
            model = yaml.safe_load((fc.HERE / compose).read_text())
            model["services"].update(yaml.safe_load((fc.HERE / "audit" / compose).read_text())["services"])
            (work / compose).write_text(json.dumps(model))
            manifest = root / "manifest.json"
            release = dict(scope="full", auditMode="CENTRAL", services=[{"service": s} for s in fc.ALL_SERVICES])
            with patch.object(fc, "HERE", work):
                manifest.write_text(json.dumps(release))
                with self.assertRaisesRegex(ValueError, "制品"):
                    fc.generate(fixture("standard"))
                plan = fixture("standard", mode="CENTRAL")
                self.assertIn("ingot-audit", fc.generate(plan)["services"])
                manifest.write_text(json.dumps(dict(release, scope="update-file")))
                with self.assertRaisesRegex(ValueError, "完整交付"):
                    fc.generate(plan)
                manifest.write_text(json.dumps(dict(release, auditMode="OFF")))
                with self.assertRaisesRegex(ValueError, "审计模式"):
                    fc.generate(plan)

    def test_only_dual_file_event_sources_receive_a_replica_address(self):
        for layout in ("standard", "enhanced"):
            plan = fixture(layout)
            for name in fc.instances(plan):
                expected = ("https://ingot-file-2:5500"
                            if layout == "enhanced" and name in ("iam", "member") else None)
                self.assertEqual(json.loads(fc.options(name, plan)).get("ingot.file.source.event-replica"),
                                 expected)

    def test_auth_split_budget_is_bound_to_boot_dependencies(self):
        plan = fixture("enhanced")
        extra = {"jdbc": 5, "requests": 5, "redis": 12}
        plan.update(
            iamFile=extra, authFile=extra, redisOther=60, redis=156, fileReplicas=1
        )
        for name, f in {"auth": 6, "iam": 6, "member": 4}.items():
            for row in plan["slots"][name].values():
                row[0] += f - row[3]
                row[3] = f
        with self.assertRaisesRegex(ValueError, "总额度"):
            fc.budget(plan)
        plan["pools"].update(gateway=0, bff=0)
        with self.assertRaises(ValueError):
            fc.budget(plan)
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)

            def boot(role, driver):
                lib = io.BytesIO()
                with zipfile.ZipFile(lib, "w") as nested:
                    nested.writestr("META-INF/services/java.sql.Driver", driver)
                jar = root / (role + ".jar")
                with zipfile.ZipFile(jar, "w") as archive:
                    archive.writestr("BOOT-INF/classes/App.class", b"app")
                    archive.writestr("BOOT-INF/lib/lib.jar", lib.getvalue())
                return hashlib.sha256(jar.read_bytes()).hexdigest()

            plan["noJdbcJars"] = {
                k: boot(k, "com.alibaba.druid.proxy.DruidDriver")
                for k in ("gateway", "bff")
            }
            fc.verify_no_jdbc(plan, root)
            self.assertEqual(
                fc.budget(plan)[1], {"mysql": 130, "redis": 156, "fileMysql": 20}
            )
            for key, val in (
                ("mysql", 129),
                ("redis", 155),
                ("authFile", dict(extra, jdbc=4)),
                ("group", "PROD_GROUP"),
            ):
                with self.subTest(key=key), self.assertRaises(ValueError):
                    fc.budget(dict(plan, **{key: val}))
            with self.assertRaisesRegex(ValueError, "制品目录"):
                fc.verify_no_jdbc(plan, None)
            digest = boot("gateway", "com.mysql.cj.jdbc.Driver")
            with self.assertRaisesRegex(ValueError, "摘要"):
                fc.verify_no_jdbc(plan, root)
            plan["noJdbcJars"]["gateway"] = digest
            with self.assertRaisesRegex(ValueError, "驱动"):
                fc.verify_no_jdbc(plan, root)

    def test_physical_connection_groups(self):
        extra = {"requests": 5, "jdbc": 5, "redis": 12}
        plan = dict(fixture("enhanced"), iamFile=extra, authFile=extra, redis=150)
        self.assertFalse(fc.mysql_groups(plan))
        for group in ("DEV_GROUP", "TEST_GROUP"):
            plan.update(mysqlGroups=True, group=group)
            originals = fc.original_steps(plan)
            self.assertTrue(originals)
            for role in fc.instances(plan):
                settings = json.loads(fc.options(role, plan))
                group_sql = (
                    "SET RESOURCE GROUP FC3_F"
                    if role.endswith("-file")
                    else "SET RESOURCE GROUP FC3_B"
                )
                self.assertEqual(
                    settings.get(".".join(fc.INIT_PATH)),
                    [*originals, group_sql] if role in fc.GROUP_ROLES else None,
                )
                self.assertIs(
                    settings.get(
                        "ingot.file-isolation.mysql-resource-group-enabled", False
                    ),
                    role in ("auth-file", "iam-file", "member"),
                )
        for bad in (
            dict(plan, group="PROD_GROUP"),
            dict(plan, layout="standard"),
            dict(plan, mysqlGroups="true"),
            dict(fixture("enhanced"), mysqlGroups=True),
        ):
            with self.assertRaises(ValueError):
                fc.mysql_groups(bad)
        for sql in (None, [], [""], ["set resource  group arbitrary"]):
            with self.assertRaises(ValueError):
                fc.apply_groups({}, "member", plan, sql)

    def test_auth_split_discovery_and_routes(self):
        plan = fixture("enhanced")
        plan.update(
            iamFile={"requests": 5, "jdbc": 5, "redis": 12},
            authFile={"requests": 5, "jdbc": 5, "redis": 12},
            redis=150,
        )
        services = fc.generate(plan)["services"]
        self.assertEqual(services["ingot-auth-file"]["cpuset"], plan["fileCpus"])
        for name in fc.instances(plan):
            env = fc.environment(name, plan)
            settings = json.loads(env["SPRING_APPLICATION_JSON"])
            self.assertEqual(
                settings["ingot.security.session-authority.base-url"],
                fc.origins(fc.PORTS)["auth"],
            )
            peers = settings["spring.cloud.discovery.client.simple.instances"]
            self.assertEqual(
                peers["in-service-auth"], [{"uri": fc.origins(fc.PORTS)["auth"]}]
            )
            if name in ("file", "member", "iam-file"):
                self.assertEqual(env["FC1_AUTH_ORIGIN"], "https://ingot-auth-file:5543")
            if name in ("auth", "auth-file"):
                split = name == "auth-file"
                self.assertEqual(
                    settings["ingot.file-isolation.auth-role"],
                    "FILE" if split else "BUSINESS",
                )
                self.assertEqual(env["FC1_ENABLED"], "true" if split else "false")
                self.assertEqual(
                    settings["spring.datasource.druid.max-active"], 5 if split else 36
                )
                self.assertEqual("ingot.file-isolation.jdbc" in settings, split)

    def test_dedicated_iam_budget_and_routes(self):
        plan = fixture("enhanced")
        plan.update(redisOther=60, redis=140, fileReplicas=1)
        for name, f in {"auth": 6, "iam": 6, "member": 4}.items():
            for row in plan["slots"][name].values():
                row[0] += f - row[3]
                row[3] = f
        self.assertEqual(
            fc.budget(plan)[1], {"mysql": 136, "redis": 124, "fileMysql": 20}
        )
        plan.update(iamFile={"jdbc": 5, "requests": 5, "redis": 12}, mysql=145)
        self.assertEqual(
            fc.budget(plan)[1], {"mysql": 145, "redis": 140, "fileMysql": 20}
        )
        for key, value in (
            ("mysql", 144),
            ("redis", 139),
            ("layout", "standard"),
            ("group", "PROD_GROUP"),
            ("iamFile", False),
            ("iamFile", {}),
            ("iamFile", dict(plan["iamFile"], jdbc=4)),
            ("iamFile", dict(plan["iamFile"], requests=True)),
        ):
            with self.subTest(key=key), self.assertRaises(ValueError):
                fc.generate(dict(plan, **{key: value}))
        services = fc.generate(plan)["services"]
        self.assertEqual(services["ingot-iam-file"]["cpuset"], plan["fileCpus"])
        self.assertEqual(services["ingot-iam"]["cpuset"], plan["businessCpus"])
        for name in fc.instances(plan):
            env = fc.environment(name, plan)
            settings = json.loads(env["SPRING_APPLICATION_JSON"])
            peers = settings["spring.cloud.discovery.client.simple.instances"]
            self.assertEqual(
                peers["in-service-iam"], [{"uri": "https://ingot-iam:5200"}]
            )
            if name in ("member", "file"):
                self.assertEqual(env["FC1_IAM_ORIGIN"], "https://ingot-iam-file:5546")
            if name == "auth":
                self.assertIn("FC1_IAM_FILE_SHA256", env["FC1_IAM_PEER_SHA256"])
            if name == "iam":
                self.assertEqual(env["FC1_ISOLATION_ENABLED"], "false")
                self.assertNotIn("ingot.file-isolation.jdbc", settings)
                self.assertEqual(settings["spring.datasource.druid.max-active"], 16)
            if name == "iam-file":
                self.assertEqual(settings["server.address"], "127.0.0.1")
                self.assertEqual(settings["ingot.file-isolation.jdbc"]["total"], 15)
                self.assertEqual(settings["spring.datasource.druid.max-active"], 5)

    def test_capacity_logging_is_opt_in_and_limited_to_two_receivers(self):
        for group in ("DEV_GROUP", "TEST_GROUP", "PROD_GROUP"):
            base = fixture("enhanced", group)
            plan = dict(base, receiverLogging="capacity")
            self.assertEqual(
                fc.generate(base), fc.generate(dict(base, receiverLogging="group"))
            )
            if group == "PROD_GROUP":
                with self.assertRaises(ValueError):
                    fc.generate(plan)
                continue
            for name in fc.SERVICES:
                before, after = fc.environment(name, base), fc.environment(name, plan)
                if name in ("auth", "iam"):
                    self.assertEqual(after.pop("MYBATIS_SHOW_SQL"), "false")
                    options = json.loads(before.pop("SPRING_APPLICATION_JSON"))
                    options.update(
                        {"logging.level." + k: v for k, v in fc.RECEIVER_LEVELS.items()}
                    )
                    self.assertEqual(
                        json.loads(after.pop("SPRING_APPLICATION_JSON")), options
                    )
                self.assertEqual(before, after)
        with self.assertRaises(ValueError):
            fc.generate(dict(fixture("standard"), receiverLogging="unknown"))

    def test_invalid_capacity_and_inventory(self):
        plan = fixture("enhanced")
        for key, value in [
            ("mysql", 125),
            ("fileMysql", 31),
            ("redis", 91),
            ("admissionPoints", 2),
            ("fileReplicas", True),
            ("fileCpus", "2,4"),
            ("group", "OTHER"),
            ("images", {}),
            ("heapMiB", 1536),
        ]:
            with self.subTest(key=key), self.assertRaises(ValueError):
                fc.generate(dict(plan, **{key: value}))
        for slots in (
            [41, 32, 4, 2],
            [42, 0, 4, 2],
            [43, 37, 4, 2],
            [42, 32, 0, False],
        ):
            plan["slots"]["auth"]["jdbc"] = slots
            with self.assertRaises(ValueError):
                fc.generate(plan)
        with self.assertRaises(ValueError):
            fc.generate(fixture("independent"))

    def test_groups_peers_and_opt_in(self):
        for group in ("DEV_GROUP", "TEST_GROUP", "PROD_GROUP"):
            for name in fc.CONTROL:
                cfg = fc.HERE.parents[1] / "nacos" / group
                text, docs = fc.preflight.configuration(cfg, name)
                self.assertEqual(
                    fc.preflight.effective_field(
                        docs, ("ingot", "file-isolation", "enabled"), None
                    ),
                    "${FC1_ISOLATION_ENABLED:false}",
                )
                env = fc.environment(name, fixture("standard", group))
                needed = required_names(text, env, name)
                self.assertTrue(
                    {"FC1_PEER_SHA256", "FC1_KEY_STORE", "FC1_STORE_PASSWORD"} <= needed
                )
                if name in ("iam", "member"):
                    self.assertIn("FC1_AUTH_ORIGIN", needed)
                    self.assertNotIn(
                        "FC1_AUTH_ORIGIN",
                        required_names(text, {"FC1_BUSINESS_ENABLED": "true"}, name),
                    )
                if name == "auth":
                    self.assertIn("FC1_IAM_PEER_SHA256", needed)
        envs = {s: fc.environment(s, fixture("standard")) for s in fc.CONTROL}
        self.assertEqual([], file_issues(envs))
        for key, value in (
            ("FC1_ISOLATION_ENABLED", "false"),
            ("FC1_PEER_SHA256", "x"),
            ("FC1_MEMBER_PEER_SHA256", envs["auth"]["FC1_PEER_SHA256"]),
        ):
            self.assertTrue(
                file_issues(envs | {"iam": dict(envs["iam"], **{key: value})})
            )

    @unittest.skipUnless(shutil.which("docker"), "需 Docker Compose CLI")
    def test_expanded_profiles_and_drift(self):
        for layout, dedicated, mode in (
            ("standard", False, "LOCAL"),
            ("enhanced", False, "LOCAL"),
            ("independent", False, "LOCAL"),
            ("enhanced", True, "LOCAL"),
            ("enhanced", "dual", "LOCAL"),
            ("standard", False, "OFF"),
            ("standard", False, "CENTRAL"),
            ("enhanced", "dual", "CENTRAL"),
            ("independent", False, "CENTRAL"),
        ):
            with self.subTest(layout=layout, mode=mode), tempfile.TemporaryDirectory() as folder:
                root = Path(folder)
                plan = fixture(layout, mode=mode)
                if mode == "CENTRAL":
                    plan["mysql"] += plan["pools"]["audit"]
                if layout == "enhanced":
                    plan["receiverLogging"] = "capacity"
                if dedicated:
                    plan.update(
                        iamFile={"jdbc": 5, "requests": 5, "redis": 12}, redis=140
                    )
                if dedicated == "dual":
                    plan.update(authFile=dict(plan["iamFile"]))
                env = {
                    "FC1_AUTH_FILE_STORE_PASSWORD": "auth-dedicated-store-password",
                    "FC1_IAM_FILE_SHA256": "e" * 64,
                    "FC1_IAM_FILE_STORE_PASSWORD": "dedicated-store-password",
                    "PATH": os.environ["PATH"],
                    "HOME": os.environ["HOME"],
                    "DOCKER_VOLUME": "/data/business",
                    "FILE_POOL_VOLUME": "/data/file",
                    "IAM_DATABASE": "ingot_iam",
                    "FC1_TLS_ROOT": "/data/tls",
                    "VIRTUAL_HOST": "site.invalid",
                    "GATEWAY_PORT": "7980",
                    "FILE_ENTRY_AUTHORITY_HMAC_KEY": "testing",
                    "FC1_EDGE_SECRET": "edge",
                }
                runtime = root / "services-env"
                runtime.mkdir()
                (runtime / "common.env").write_text(f"MYSQL_HOST=db\nREDIS_HOST=redis\nAUDIT_MODE={mode}\n")
                if mode == "CENTRAL":
                    (runtime / "audit.env").write_text("AUDIT_DATABASE_USER=fixture-audit\n")
                for name in fc.SERVICES:
                    (runtime / (name + ".env")).write_text(
                        f"MYSQL_USERNAME={name}\nMYSQL_DATABASE=ingot_{name}\n"
                    )
                with (runtime / "file.env").open("a") as out:
                    out.write("MINIO_URL=https://minio:9000\n")
                    if layout != "standard":
                        out.write("MYSQL_HOST=file-db\n")
                for index, name in enumerate(fc.CONTROL):
                    env[f"FC1_{name.upper()}_STORE_PASSWORD"] = "store-password"
                    env[f"FC1_{name.upper() if name != 'auth' else 'PROXY'}_SHA256"] = (
                        str(index) * 64
                    )
                services = {}
                for part in (
                    ("business", "file") if layout == "independent" else ("all",)
                ):
                    template = fc.generate(plan, part)
                    self.assertEqual("ingot-audit" in template["services"], mode == "CENTRAL" and part != "file")
                    text = yaml.safe_dump(template)
                    self.assertNotIn("store-password", text)
                    data = subprocess.run(
                        [
                            "docker",
                            "compose",
                            "-p",
                            "fc1",
                            "-f",
                            "-",
                            "config",
                            "--format",
                            "json",
                        ],
                        cwd=root,
                        env=env,
                        input=text,
                        text=True,
                        check=True,
                        capture_output=True,
                    )
                    services.update(json.loads(data.stdout)["services"])
                with patch.object(fc.preflight, "validate", return_value=[]):
                    cfg = fc.HERE.parents[1] / "nacos/DEV_GROUP"
                    fc.verify_runtime(plan, services, cfg)
                    if mode == "CENTRAL":
                        audit = services["ingot-audit"]
                        self.assertEqual("fixture-audit", audit["environment"]["AUDIT_DATABASE_USER"])
                        self.assertNotIn("AUDIT_DATABASE_USER", services["ingot-file"]["environment"])
                        settings = json.loads(audit["environment"]["SPRING_APPLICATION_JSON"])
                        self.assertEqual(8, settings["spring.datasource.hikari.maximum-pool-size"])
                        bad = deepcopy(services)
                        bad["ingot-audit"]["ports"] = [{"published": "5600"}]
                        with self.assertRaisesRegex(ValueError, "内部端口"):
                            fc.verify_runtime(plan, bad, cfg)
                    self.assertIn("ingot-iam", services["ingot-gateway"]["depends_on"])
                    for key in ("ingot-file", "ingot-file-2"):
                        if key not in services:
                            continue
                        self.assertIn(f"{key}:6500:127.0.0.1", services[key]["healthcheck"]["test"])
                        peers = services[key].get("depends_on", {})
                        if layout == "independent":
                            self.assertFalse(peers)
                            continue
                        self.assertIn("ingot-iam", peers)
                        self.assertEqual("ingot-iam-file" in peers, bool(dedicated))
                        self.assertEqual("ingot-auth-file" in peers, dedicated == "dual")
                        self.assertEqual(peers["ingot-iam"]["condition"], "service_healthy")
                    for weakened in (None, {"condition": "service_started"},
                                     {"condition": "service_healthy", "required": False}):
                        bad = deepcopy(services)
                        peers = bad["ingot-gateway"]["depends_on"]
                        if weakened is None:
                            del peers["ingot-iam"]
                        else:
                            peers["ingot-iam"] = weakened
                        with self.assertRaisesRegex(ValueError, "启动就绪依赖"):
                            fc.verify_runtime(plan, bad, cfg)
                    bad = deepcopy(services)
                    probe = bad["ingot-iam"]["healthcheck"]["test"]
                    self.assertTrue(probe[-1].endswith("/actuator/health/readiness"))
                    probe[-1] = probe[-1].removesuffix("/readiness")
                    with self.assertRaisesRegex(ValueError, "健康探针"):
                        fc.verify_runtime(plan, bad, cfg)
                    if dedicated == "dual":
                        for k, val in (
                            ("MYSQL_HOST", "wrong"),
                            ("FC1_ENABLED", "false"),
                            ("SERVER_ADDRESS", "0.0.0.0"),
                        ):
                            wrong = deepcopy(services)
                            wrong["ingot-auth-file"]["environment"][k] = val
                            with self.assertRaises(ValueError):
                                fc.verify_runtime(plan, wrong, cfg)
                    if dedicated:
                        for key, val in (
                            ("MYSQL_HOST", "other"),
                            ("IAM_DATABASE", "other"),
                            ("SERVER_ADDRESS", "0.0.0.0"),
                            ("FC1_ISOLATION_ENABLED", "false"),
                            ("DB_POOL_INITIAL_SIZE", "20"),
                        ):
                            bad = deepcopy(services)
                            bad["ingot-iam-file"]["environment"][key] = val
                            with self.assertRaises(ValueError):
                                fc.verify_runtime(plan, bad, cfg)
                    if layout == "enhanced":
                        for override in (
                            "MYBATIS_SHOW_SQL",
                            "LOGGING_LEVEL_ROOT",
                            "INGOT_MYBATIS_SHOW_SQL_LOG",
                        ):
                            wrong = deepcopy(services)
                            wrong["ingot-auth"]["environment"][override] = "true"
                            with self.assertRaises(ValueError):
                                fc.verify_runtime(plan, wrong, cfg)
                    for key, val in (
                        ("FC1_IAM_ORIGIN", "https://ingot-iam:5200"),
                        ("FC1_DRIVER", "LOCAL"),
                        ("MYSQL_USERNAME", "member"),
                        ("SPRING_APPLICATION_JSON", "{}"),
                        ("NACOS_GROUP", "PROD_GROUP"),
                    ):
                        wrong = deepcopy(services)
                        wrong["ingot-file"]["environment"][key] = val
                        with self.assertRaises(ValueError):
                            fc.verify_runtime(plan, wrong, cfg)
                    for key, val in (
                        ("image", "other"),
                        ("ports", [5545]),
                        ("scale", 2),
                        ("cpuset", "9"),
                        ("mem_limit", 128),
                    ):
                        wrong = deepcopy(services)
                        wrong["ingot-auth"][key] = val
                        with self.assertRaises(ValueError):
                            fc.verify_runtime(plan, wrong, cfg)
