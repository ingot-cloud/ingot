"""FC1 接收端隔离版。生成未插值的 Compose，或在内存中核对实际展开结果。"""

import argparse
import hashlib
import io
import json
import re
import subprocess
import zipfile
from copy import deepcopy
from pathlib import Path
from urllib.parse import urlsplit

import preflight
import yaml
from file_pool import HERE, PORTS, TRUST, cpu_plan, health_probe
from runtime_env import ALL_SERVICES, DEFAULT_AUDIT_MODE, SERVICES, Problem, require, services_for_mode

CONTROL = {"auth": 5543, "file": 5544, "iam": 5546, "member": 5547}
RECEIVERS = ("auth", "iam", "member")
SLOTS = ("requests", "jdbc", "redis")
FIELDS = ("total", "reserved", "overhead", "file")
OTHER_PORTS = {"security": 5050, "bff": 5400, "gateway": 7980}
# 仅供隔离站点对照 PROD_GROUP 的日志默认值。DEV_GROUP 还显式设置了 OAuth2 子级。
RECEIVER_LEVELS = {
    "root": "WARN",
    "org.springframework.web": "WARN",
    "org.springframework.security": "WARN",
    "org.springframework.security.oauth2": "WARN",
    "org.springframework.cloud": "WARN",
    "com.alibaba.nacos.client": "ERROR",
    "com.alibaba.cloud": "WARN",
    "com.ingot": "INFO",
}


def capacity_logging(plan):
    mode = plan.get("receiverLogging", "group")
    require(mode in ("group", "capacity"), "未知接收端日志档")
    require(
        mode == "group" or plan["group"] in ("DEV_GROUP", "TEST_GROUP"),
        "生产日志遵循站点配置",
    )
    return mode == "capacity"


def origins(ports):
    return {
        service: f"https://ingot-{service}:{port}" for service, port in ports.items()
    }


ROLES = ("auth", "iam")


def dedicated_roles(plan):
    return [r for r in ROLES if r + "File" in plan]


def check_driver(archive, role):
    """Druid 随框架携带代理与模拟驱动，两者均无向主库建立物理连接的实现。"""
    for name in archive.namelist():
        if name.endswith("META-INF/services/java.sql.Driver"):
            drivers = {
                line.split("#", 1)[0].strip()
                for line in archive.read(name).decode().splitlines()
            }
            require(
                drivers
                <= {
                    "",
                    "com.alibaba.druid.proxy.DruidDriver",
                    "com.alibaba.druid.mock.MockDriver",
                },
                role + " 引入 JDBC 驱动，须恢复连接预算",
            )
        require(
            not name.endswith(
                (
                    "META-INF/services/io.r2dbc.spi.ConnectionFactoryProvider",
                    "com/mysql/cj/jdbc/Driver.class",
                    "com/mysql/jdbc/Driver.class",
                    "org/mariadb/jdbc/Driver.class",
                    "org/springframework/jdbc/core/JdbcTemplate.class",
                    "com/zaxxer/hikari/HikariDataSource.class",
                )
            ),
            role + " 引入数据库能力，须恢复连接预算",
        )


def verify_no_jdbc(plan, directory):
    """核对与镜像一起封存的 Boot JAR。实机仍须独立核对出站连接。"""
    for role, digest in plan.get("noJdbcJars", {}).items():
        require(directory is not None, "零 JDBC 预算需提供 --jars 制品目录")
        path = directory / (role + ".jar")
        with path.open("rb") as stream:
            require(
                hashlib.sha256(stream.read()).hexdigest() == digest,
                role + " 制品摘要漂移",
            )
            stream.seek(0)
            with zipfile.ZipFile(stream) as archive:
                libs = [
                    k
                    for k in archive.namelist()
                    if k.startswith("BOOT-INF/lib/") and k.endswith(".jar")
                ]
                require(
                    libs
                    and any(
                        k.startswith("BOOT-INF/classes/") for k in archive.namelist()
                    ),
                    "非 Boot 制品",
                )

                check_driver(archive, role)
                for name in libs:
                    with zipfile.ZipFile(io.BytesIO(archive.read(name))) as lib:
                        check_driver(lib, role)


def mysql_groups(plan):
    """仅在独占的增强版双专池中为物理连接指定固定资源组。"""
    enabled = plan.get("mysqlGroups", False)
    require(type(enabled) is bool, "MySQL 分组开关必须为布尔值")
    if enabled:
        require(
            plan["layout"] == "enhanced"
            and plan["group"] in ("DEV_GROUP", "TEST_GROUP")
            and set(dedicated_roles(plan)) == set(ROLES),
            "MySQL 分组仅用于增强版双专池实验",
        )
    return enabled


INIT_PATH = ("spring", "datasource", "druid", "connection-init-sqls")
GROUP_ROLES = ("auth", "iam", "member", "security", "auth-file", "iam-file")


def original_steps(plan):
    cfg = yaml.safe_load(
        (HERE.parents[1] / "nacos" / plan["group"] / "in-database.yml").read_text()
    )
    return preflight.effective_field([cfg], INIT_PATH)


def apply_groups(settings, name, plan, init_sqls):
    """保留原有的字符集、SQL 模式及其他初始化步骤。只在新连接建立时分组。"""
    if not mysql_groups(plan) or name not in GROUP_ROLES:
        return
    require(
        isinstance(init_sqls, list)
        and bool(init_sqls)
        and all(
            isinstance(s, str)
            and s.strip()
            and not re.search(r"resource\s+group", s, re.IGNORECASE)
            for s in init_sqls
        ),
        "需核对 Druid 原始连接初始化配置",
    )
    group = "FC3_F" if name.endswith("-file") else "FC3_B"
    settings["spring.datasource.druid.connection-init-sqls"] = [
        *init_sqls,
        "SET RESOURCE GROUP " + group,
    ]
    if name in ("auth-file", "iam-file", "member"):
        settings["ingot.file-isolation.mysql-resource-group-enabled"] = True


def dedicated_slots(plan, role):
    """将原接收端的 F 转移至新进程，R 另列，H 必须按实例重新计入。"""
    result = {}
    for key, (_, _, h, f) in plan["slots"][role].items():
        r = plan[role + "File"][key]
        result[key] = [r + h + f, r, h, f]
    return result


def release_mode():
    """标准交付使用已验包的模式。源码和直接部署工具不另设模式开关。"""
    manifest = HERE.parent / "manifest.json"
    if not manifest.is_file():
        return None
    release = json.loads(manifest.read_text())
    require(release["scope"] == "full", "文件隔离拓扑需要完整交付包")
    mode = release.get("auditMode", DEFAULT_AUDIT_MODE)
    require(
        {row["service"] for row in release["services"]} == set(services_for_mode(mode)),
        "交付服务范围与审计模式不一致",
    )
    return mode


def planned_services(plan):
    return ALL_SERVICES if "audit" in plan["images"] else SERVICES


def budget(plan):
    layout = plan["layout"]
    require(layout in ("standard", "enhanced", "independent"), "未知布局")
    require(plan["group"] in ("DEV_GROUP", "TEST_GROUP", "PROD_GROUP"), "无效分组")
    capacity_logging(plan)
    mysql_groups(plan)
    count = plan["fileReplicas"]
    require(
        type(count) is int and count in (1, 2) and (layout != "standard" or count == 1),
        "标准版只能有一个 File，其他规格支持一至两个 File",
    )
    require(
        type(plan["admissionPoints"]) is int and plan["admissionPoints"] == 1,
        "多个独立入口没有共享额度，禁止切换",
    )
    sets = cpu_plan(plan.get("businessCpus"), plan.get("fileCpus"))
    require(bool(sets) == (layout == "enhanced"), "仅增强版须显式划分两个 CPU 集合")
    mode = release_mode()
    expected = set(services_for_mode(mode) if mode is not None else planned_services(plan))
    require(set(plan["images"]) == expected, "服务制品与完整拓扑不一致，请核对 AUDIT_MODE")
    for service, ref in plan["images"].items():
        require(
            re.fullmatch(
                r"[A-Za-z0-9./:_-]+/ingot/" + service + r"@sha256:[a-f0-9]{64}", ref
            ),
            "请按服务锁定实际镜像摘要",
        )
    require(set(plan["pools"]) == expected, "须为每个已启用服务提供连接池预算")
    free = plan.get("noJdbcJars", {})
    require(
        isinstance(free, dict) and set(free) <= {"gateway", "bff"},
        "仅支持无 JDBC 的 Gateway/BFF",
    )
    if free:
        require(
            layout == "enhanced"
            and plan["group"] != "PROD_GROUP"
            and "authFile" in plan,
            "仅用于 Auth 专池容量验证",
        )
        for role, digest in free.items():
            require(
                isinstance(digest, str)
                and re.fullmatch("[a-f0-9]{64}", digest)
                and type(plan["pools"][role]) is int
                and plan["pools"][role] == 0,
                "须逐一绑定无 JDBC 的制品",
            )
    numbers = [
        *(n for k, n in plan["pools"].items() if k not in free),
        plan["mysql"],
        plan["redis"],
        plan["redisOther"],
        plan["mysqlOther"],
        plan["heapMiB"],
        plan["memoryMiB"],
    ]
    if layout != "standard":
        numbers.extend([plan["fileMysql"], plan["fileMysqlOther"]])
    require(all(type(v) is int and v > 0 for v in numbers), "资源清单缺少正整数预算")
    require(plan["heapMiB"] < plan["memoryMiB"], "堆须保留非堆空间")
    # 接收端按下方 Q 计费，File 依布局单列。其他业务服务（含审计）按连接池上限计费。
    db = plan["mysqlOther"] + sum(plan["pools"][k] for k in expected - CONTROL.keys())
    redis = plan["redisOther"]
    require(set(plan["slots"]) == set(RECEIVERS), "须列明所有接收端")
    for service in RECEIVERS:
        slots = plan["slots"][service]
        require(set(slots) == set(SLOTS), "缺少接收端预算")
        for resource, row in slots.items():
            require(
                len(row) == 4 and all(type(n) is int for n in row), "须填写 Q R H F"
            )
            q, r, h, f = row
            actual = plan["pools"][service] if resource == "jdbc" else r
            require(
                actual >= r > 0 and h >= 0 and 0 < f <= 128 and actual + h + f <= q,
                f"{service} {resource} 无法保留业务额度",
            )
        db += slots["jdbc"][0]
        redis += slots["redis"][0]
    for role in dedicated_roles(plan):
        extra = plan[role + "File"]
        require(
            layout == "enhanced" and plan["group"] != "PROD_GROUP",
            role + " 专池仅用于增强版隔离验证",
        )
        require(
            isinstance(extra, dict)
            and set(extra) == set(SLOTS)
            and all(type(n) is int and n > 0 for n in extra.values())
            and extra["jdbc"] >= 5,
            role + " 文件实例须单列请求、数据库启动与 Redis 预留",
        )
        dedicated = dedicated_slots(plan, role)
        # 业务实例仍按原 Q-F 计费，不能将 Q 内未使用的余量借给文件实例。
        db += dedicated["jdbc"][0] - plan["slots"][role]["jdbc"][3]
        redis += dedicated["redis"][0] - plan["slots"][role]["redis"][3]
    files = count * plan["pools"]["file"]
    if layout == "standard":
        db += files
    else:
        require(
            files + plan["fileMysqlOther"] <= plan["fileMysql"],
            "独立 File 库总额度不足",
        )
    require(
        db <= plan["mysql"] and redis <= plan["redis"], "共享 MySQL 或 Redis 总额度不足"
    )
    return sets, {
        "mysql": db,
        "redis": redis,
        "fileMysql": 0 if layout == "standard" else files + plan["fileMysqlOther"],
    }


def check_plan(plan):
    return budget(plan)[0]


def underlying(name):
    return name.removesuffix("-file")


def instances(plan):
    return [*planned_services(plan), *(role + "-file" for role in dedicated_roles(plan))]


def options(name, plan):
    role = underlying(name)
    peers = origins(PORTS) | {
        k: f"http://ingot-{k}:{v}" for k, v in OTHER_PORTS.items()
    }
    settings = {
        "spring.cloud.nacos.discovery.enabled": False,
        "spring.cloud.discovery.client.simple.instances": {
            "in-service-" + k: [{"uri": endpoint}] for k, endpoint in peers.items()
        },
        "ingot.security.session-authority.base-url": peers["auth"],
        "ingot.core.request-log": False,
    }
    if mysql_groups(plan):
        apply_groups(settings, name, plan, original_steps(plan))
    if role not in plan.get("noJdbcJars", {}):
        settings["spring.datasource.druid.max-active"] = plan["pools"][role]
    if role == "audit":
        # 审计独立使用 Boot JDBC，不导入业务库的 in-database.yml。
        settings["spring.datasource.hikari.maximum-pool-size"] = plan["pools"][role]
    if role in ("auth", "iam") and capacity_logging(plan):
        settings.update({"logging.level." + k: v for k, v in RECEIVER_LEVELS.items()})
    if name == "auth":
        settings["ingot.security.mutation-peer.base-url"] = peers["iam"]
    if role in ("iam", "member") and plan["fileReplicas"] == 2:
        settings["ingot.file.source.event-replica"] = f"https://ingot-file-2:{PORTS['file']}"
    if role in RECEIVERS:
        slots = plan["slots"][role]
        if name.endswith("-file"):
            slots = dedicated_slots(plan, role)
            settings["ingot.file-isolation." + role + "-role"] = "FILE"
            settings["spring.datasource.druid.max-active"] = slots["jdbc"][1]
            settings["server.address"] = "127.0.0.1"
        settings["server.tomcat.threads.max"] = slots["requests"][1]
        if name in dedicated_roles(plan):
            settings["ingot.file-isolation." + role + "-role"] = "BUSINESS"
            return json.dumps(settings, separators=(",", ":"))
        for resource, values in slots.items():
            settings["ingot.file-isolation." + resource] = dict(
                zip(FIELDS, values), replicas=1
            )
    return json.dumps(settings, separators=(",", ":"))


def variable(key):
    return "${" + key + ":?missing " + key + "}"


def environment(name, plan):
    env = {
        "SPRING_APPLICATION_JSON": options(name, plan),
        "NACOS_GROUP": plan["group"],
        "SPRING_PROFILES_ACTIVE": plan["group"].split("_")[0].lower(),
        "JAVA_TOOL_OPTIONS": TRUST + " -Xmx" + str(plan["heapMiB"]) + "m",
        "DRUID_WEB_STAT_ENABLED": "false",
        "FC1_ENABLED": "false",
    }
    if underlying(name) in ("auth", "iam") and capacity_logging(plan):
        env["MYBATIS_SHOW_SQL"] = "false"
    instance, name = name, underlying(name)
    if name not in CONTROL:
        return env
    password = variable("FC1_" + instance.upper().replace("-", "_") + "_STORE_PASSWORD")
    env.update(
        SERVER_SSL_ENABLED="true",
        SERVER_SSL_KEY_STORE_TYPE="PKCS12",
        SERVER_SSL_KEY_STORE="file:/etc/ingot/fc1/server.p12",
        SERVER_SSL_KEY_STORE_PASSWORD=password,
        FC1_STORE_PASSWORD=password,
        FC1_KEY_STORE="/etc/ingot/fc1/server.p12",
        FC1_TRUST_STORE="/etc/ingot/fc1/trust.p12",
        FC1_CONTROL_PORT=str(CONTROL[name]),
        FC1_ISOLATION_ENABLED="false" if instance in dedicated_roles(plan) else "true",
        FC1_PEER_SHA256=variable(
            "FC1_PROXY_SHA256" if name == "file" else "FC1_FILE_SHA256"
        ),
    )
    if name in ("auth", "file"):
        env.update(
            FC1_ENABLED="false" if instance in dedicated_roles(plan) else "true",
            FILE_ENTRY_AUTHORITY_HMAC_KEY=variable("FILE_ENTRY_AUTHORITY_HMAC_KEY"),
        )
    if name in ("auth", "iam"):
        env["FC1_MEMBER_PEER_SHA256"] = variable("FC1_MEMBER_SHA256")
    if name == "auth":
        env["FC1_IAM_PEER_SHA256"] = variable(
            "FC1_IAM_FILE_SHA256" if "iamFile" in plan else "FC1_IAM_SHA256"
        )
    else:
        env.update(
            FC1_BUSINESS_ENABLED="true", FC1_AUTH_ORIGIN=receiver_origin(plan, "auth")
        )
    if name in ("iam", "member"):
        env["FC1_FILE_ORIGIN"] = origins(PORTS)["file"]
    if name in ("member", "file"):
        env["FC1_IAM_ORIGIN"] = receiver_origin(plan, "iam")
    if name == "file":
        env.update(
            FC1_MEMBER_ORIGIN=origins(CONTROL)["member"],
            FC1_DATA_PORT="5545",
            FC1_DRIVER="MINIO",
            FC1_EDGE_SECRET=variable("FC1_EDGE_SECRET"),
        )
    return env


def receiver_origin(plan, role):
    suffix = "-file" if role in dedicated_roles(plan) else ""
    return f"https://ingot-{role}{suffix}:{CONTROL[role]}"


def startup_dependencies(name, plan):
    # 静态发现不感知就绪状态。只约束同一 Compose 内的服务，接收端并行启动。
    if name == "gateway":
        return ("auth", "iam", "member", "bff", "security")
    if name == "file" and plan["layout"] != "independent":
        return (*RECEIVERS, *(role + "-file" for role in dedicated_roles(plan)))
    return ()


def generate(plan, part="all"):
    sets = check_plan(plan)
    split = plan["layout"] == "independent"
    require(
        part in (("business", "file") if split else ("all",)),
        "独立版必须按主机分别生成",
    )
    compose = HERE / "docker-compose.standalone.yml"
    result = yaml.safe_load(compose.read_text())
    templates = result["services"]
    if "audit" in plan["images"] and "ingot-audit" not in templates:
        # 正式全量包已合入同一模板，直接部署工具从源码片段补入。
        fragment = HERE / "audit" / compose.name
        require(release_mode() is None and fragment.is_file(), "缺少集中审计编排")
        templates.update(yaml.safe_load(fragment.read_text())["services"])
    require(set(templates) == {"ingot-" + s for s in planned_services(plan)}, "编排服务范围不符")
    result["services"] = {}
    for name in instances(plan):
        role = underlying(name)
        if split and (name == "file") != (part == "file"):
            continue
        for index in range(plan["fileReplicas"] if name == "file" else 1):
            key = "ingot-" + name + ("-2" if index else "")
            spec = deepcopy(templates["ingot-" + role])
            if dependencies := startup_dependencies(name, plan):
                spec["depends_on"] = {
                    "ingot-" + peer: {"condition": "service_healthy"}
                    for peer in dependencies
                }
            spec.update(
                image=plan["images"][role], mem_limit=str(plan["memoryMiB"]) + "m"
            )
            if sets:
                spec["cpuset"] = sets[int(name in ("file", "iam-file", "auth-file"))]
            spec["environment"].extend(
                k + "=" + v for k, v in environment(name, plan).items()
            )
            spec["volumes"].append(variable("FC1_TLS_ROOT") + "/ca:/etc/ingot/ca:ro")
            if role in CONTROL:
                # 两个 File 共用证书。分别核对代理服务名和发件箱使用的第二主机名。
                spec["healthcheck"]["test"] = health_probe(role, key)
                spec["volumes"].append(
                    variable("FC1_TLS_ROOT") + "/" + name + ":/etc/ingot/fc1:ro"
                )
            if name in ("file", "iam-file", "auth-file"):
                spec["volumes"] = [
                    v for v in spec["volumes"] if not v.endswith(":/ingot-data")
                ]
                spec["volumes"].append(
                    variable("FILE_POOL_VOLUME") + "/" + key + ":/ingot-data"
                )
            result["services"][key] = spec
    return result


def verify_runtime(plan, services, directory):
    """只接受由本次冻结模板展开的环境，绝不输出实际值。"""
    sets = check_plan(plan)
    keys = {"ingot-" + s: s for s in instances(plan)}
    if plan["fileReplicas"] == 2:
        keys["ingot-file-2"] = "file"
    require(set(services) == set(keys), "服务集合与冻结清单不符")
    values, configs, mounts = {}, {}, {}
    for key, name in keys.items():
        role = underlying(name)
        spec = services[key]
        env = spec["environment"]
        dependencies = spec.get("depends_on", {})
        require(
            set(dependencies) == {
                "ingot-" + peer for peer in startup_dependencies(name, plan)
            }
            and all(
                rule.get("condition") == "service_healthy"
                and rule.get("required", True) is True
                for rule in dependencies.values()
            ),
            key + " 启动就绪依赖漂移",
        )
        if role in CONTROL:
            probe = spec.get("healthcheck", {})
            require(
                not probe.get("disable")
                and probe.get("test") == health_probe(role, key),
                key + " 本机健康探针漂移",
            )
        require(
            spec["image"] == plan["images"][role]
            and not spec.get("command")
            and not spec.get("entrypoint")
            and int(spec.get("scale", 1))
            == int(spec.get("deploy", {}).get("replicas", 1))
            == 1,
            key + " 制品、命令或副本漂移",
        )
        if name != "gateway":
            require(not spec.get("ports"), key + " 不允许发布内部端口")
        require(
            spec.get("cpuset")
            == (sets[int(name in ("file", "iam-file", "auth-file"))] if sets else None)
            and int(spec["mem_limit"]) == plan["memoryMiB"] * 1024**2,
            key + " CPU 分组或内存上限漂移",
        )
        # 容器实际环境由 Compose 展开。不得允许 env_file 插入未冻结的替代参数。
        if role in ("auth", "iam") and capacity_logging(plan):
            require(
                not any(
                    k.startswith(("LOGGING_", "LOG_LEVEL_", "INGOT_MYBATIS_"))
                    for k in env
                ),
                key + " 容量日志档存在额外覆盖",
            )
        for name_key, value in environment(name, plan).items():
            if not value.startswith("${"):
                require(env.get(name_key) == value, key + " 运行参数漂移 " + name_key)
        require(
            env.get("SPRING_APPLICATION_JSON") == options(name, plan)
            and env.get("NACOS_GROUP") == plan["group"]
            and env.get("SPRING_PROFILES_ACTIVE")
            == plan["group"].split("_")[0].lower(),
            key + " 发现、配置组或预算漂移",
        )
        require(
            not any(
                k.startswith(
                    (
                        "SPRING_CLOUD_",
                        "SPRING_DATASOURCE_",
                        "INGOT_FILE_",
                        "SERVER_TOMCAT_",
                        "MANAGEMENT_SERVER_",
                        "JAVA_OPTS",
                        "_JAVA_OPTIONS",
                        "JDK_JAVA_OPTIONS",
                    )
                )
                or (
                    name.endswith("-file")
                    and k.startswith(("DB_POOL_", "SERVER_ADDRESS"))
                )
                or (name != "gateway" and k.startswith("VIRTUAL_"))
                for k in env
            ),
            key + " 存在额外运行覆盖",
        )
        if role in CONTROL:
            require(
                env["SERVER_SSL_ENABLED"] == "true"
                and env["FC1_CONTROL_PORT"] == str(CONTROL[role])
                and env["SERVER_PORT"] == str(PORTS[role]),
                key + " 专用端口不符",
            )
        if name == "file":
            endpoint = urlsplit(env["MINIO_URL"])
            require(
                env.get("FC1_DATA_PORT") == "5545"
                and env.get("FC1_DRIVER") == "MINIO"
                and endpoint.scheme == "https"
                and endpoint.hostname
                and endpoint.port != 0
                and endpoint.username is None
                and endpoint.path in ("", "/")
                and not endpoint.query
                and not endpoint.fragment,
                "须单独核验私有 HTTPS MinIO",
            )
        for peer, port in (
            ("AUTH", 5543),
            ("IAM", 5546),
            ("MEMBER", 5547),
            ("FILE", 5500),
        ):
            param = "FC1_" + peer + "_ORIGIN"
            if param in env:
                expected = (
                    receiver_origin(plan, peer.lower())
                    if peer in ("AUTH", "IAM")
                    else f"https://ingot-{peer.lower()}:{port}"
                )
                require(env[param] == expected, key + " 来源端点漂移")
        paths = [
            Path(v["source"]) for v in spec["volumes"] if v["target"] == "/ingot-data"
        ]
        require(len(paths) == 1 and paths[0].is_absolute(), key + " 缺少持久目录")
        mounts[key] = paths[0].resolve()
        require(values.setdefault(name, env) == env, "File 副本环境不一致")
    for key, path in mounts.items():
        if keys[key] in ("file", "iam-file", "auth-file"):
            require(
                all(
                    not (path.is_relative_to(other) or other.is_relative_to(path))
                    for k, other in mounts.items()
                    if k != key
                ),
                "File 卷重叠",
            )
    file = values["file"]
    mode = file.get("AUDIT_MODE", DEFAULT_AUDIT_MODE)
    require(release_mode() in (None, mode) and planned_services(plan) == services_for_mode(mode),
            "运行 AUDIT_MODE 与交付拓扑不一致")
    for name in planned_services(plan):
        env = values[name]
        for param in (
            "NACOS_NAMESPACE",
            "NACOS_SERVER_ADDR",
            "REDIS_HOST",
            "REDIS_PORT",
            "REDIS_DATABASE",
        ):
            require(env.get(param) == file.get(param), "共享依赖不一致 " + param)
        if name == "audit":
            require(env.get("AUDIT_BIND") == "0.0.0.0" and env.get("SERVER_PORT") == "5600",
                    "审计服务内部监听漂移")
            require(env.get("AUDIT_DATABASE", "ingot_audit") != file["MYSQL_DATABASE"]
                    and env["AUDIT_DATABASE_USER"] != file["MYSQL_USERNAME"], "须独立审计库及账号")
        if name not in RECEIVERS:
            continue
        shared = (env["MYSQL_HOST"].lower(), env.get("MYSQL_PORT", "3306")) == (
            file["MYSQL_HOST"].lower(),
            file.get("MYSQL_PORT", "3306"),
        )
        require(shared == (plan["layout"] == "standard"), "库实例与规格不符")
        require(
            file["MYSQL_DATABASE"]
            != env.get("IAM_DATABASE" if name == "iam" else "MYSQL_DATABASE")
            and file["MYSQL_USERNAME"] != env["MYSQL_USERNAME"],
            "须独立 File 库及账号",
        )
    require(directory.name == plan["group"], "Nacos 目录与清单不符")
    for service in planned_services(plan):
        configs[service] = preflight.configuration(directory, service)
        if service in GROUP_ROLES and mysql_groups(plan):
            require(
                preflight.effective_field(configs[service][1], INIT_PATH)
                == original_steps(plan),
                service + " 主库物理连接初始化配置漂移",
            )
        if service in CONTROL:
            documents = configs[service][1]
            require(
                preflight.effective_field(
                    documents, ("ingot", "file-isolation", "enabled"), None
                )
                == "${FC1_ISOLATION_ENABLED:false}",
                service + " 缺少隔离开关",
            )
    issues = []
    for role in dedicated_roles(plan):
        dedicated = values.pop(role + "-file")
        business = values[role]
        # 除固定角色配置与独立证书口令外，业务和专池读取完全相同的运行材料。
        different = {
            "FC1_ISOLATION_ENABLED",
            "FC1_ENABLED",
            "SPRING_APPLICATION_JSON",
            "SERVER_SSL_KEY_STORE_PASSWORD",
            "FC1_STORE_PASSWORD",
        }
        require(
            {k: v for k, v in business.items() if k not in different}
            == {k: v for k, v in dedicated.items() if k not in different},
            role + " 双实例权威库或运行材料不一致",
        )
        issues.extend(
            preflight.validate({role: configs[role]}, {role: business}, plan["group"])
        )
        # 联合预检使用承担文件接收的实例。业务实例不具备文件监听与文件额度。
        values[role] = dedicated
    issues.extend(preflight.validate(configs, values, plan["group"]))
    require(not issues, "运行材料未通过 preflight，请单独执行核对")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("plan", type=Path)
    parser.add_argument("destination", type=Path)
    parser.add_argument("--check", type=Path, metavar="NACOS_GROUP_DIR")
    parser.add_argument("--jars", type=Path, help="与清单镜像对应的无 JDBC 服务制品")
    args = parser.parse_args()
    plan = json.loads(args.plan.read_text())
    totals = budget(plan)[1]
    verify_no_jdbc(plan, args.jars)
    print("预算", totals)
    parts = ("business", "file") if plan["layout"] == "independent" else ("all",)
    templates = {part: generate(plan, part) for part in parts}
    if args.check:
        services = {}
        for part, template in templates.items():
            path = args.destination / (part + ".yml")
            require(
                path.read_text() == yaml.safe_dump(template, sort_keys=False),
                "模板与冻结清单不符",
            )
            process = subprocess.run(
                ["docker", "compose", "-f", path.name, "config", "--format", "json"],
                cwd=args.destination,
                capture_output=True,
                timeout=45,
                check=False,
            )
            require(process.returncode == 0, "Compose 展开失败，请核对输入材料")
            expanded = json.loads(process.stdout)["services"]
            require(set(expanded) == set(template["services"]), "实际服务与模板不符")
            services.update(expanded)
        verify_runtime(plan, services, args.check)
        print("静态预检通过，仍须逐跳核验实际发现、证书、物理资源和统一入口")
    else:
        args.destination.mkdir(mode=0o700)
        for part, template in templates.items():
            (args.destination / (part + ".yml")).write_text(
                yaml.safe_dump(template, sort_keys=False)
            )


if __name__ == "__main__":
    try:
        main()
    except Problem as error:
        raise SystemExit(str(error)) from None
    except (
        KeyError,
        OSError,
        ValueError,
        TypeError,
        subprocess.SubprocessError,
        yaml.YAMLError,
        zipfile.BadZipFile,
    ):
        raise SystemExit("清单、展开结果或 Nacos 输入无效，未输出材料") from None
