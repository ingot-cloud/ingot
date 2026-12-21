"""从单机交付模板生成 FC1 隔离规格，核验 Compose 展开后的实际配置。"""
import argparse
import json
import re
import subprocess
from copy import deepcopy
from pathlib import Path

import yaml

HERE = Path(__file__).resolve().parent
PORTS = {"auth": 5100, "iam": 5200, "member": 5300, "file": 5500}


def node(name):
    return "ingot-file" if name == "file" else "ingot-file-" + name


TRUST = "-Djavax.net.ssl.trustStore=/etc/ingot/ca/internal.jks -Djavax.net.ssl.trustStoreType=JKS"


def origin(name):
    return f"https://{node(name)}:{PORTS[name]}"


def health_probe(name, host=None):
    host = host or node(name)
    port = PORTS[name] + 1000
    path = "/actuator/health" + ("/readiness" if name in ("iam", "auth") else "")
    # 仅探测当前副本，在本机回环地址上验证证书的服务名。
    return ["CMD", "curl", "--fail", "--silent", "--show-error", "--output", "/dev/null",
            "--noproxy", "*", "--cacert", "/etc/ingot/ca/internal.crt",
            "--resolve", f"{host}:{port}:127.0.0.1", f"https://{host}:{port}{path}"]


def settings():
    # 独立静态发现仅影响文件池，Nacos 配置仍与业务实例共享。
    return {
        "spring.cloud.nacos.discovery.enabled": False,
        "spring.cloud.discovery.client.simple.instances": {
            "in-service-" + name: [{"uri": origin(name)}] for name in PORTS
        } | {"in-service-security": [{"uri": "http://ingot-security:5050"}]},
        "ingot.security.session-authority.base-url": origin("auth"),
        "ingot.security.mutation-peer.base-url": origin("iam"),
        "ingot.core.request-log": False,
        "spring.datasource.druid.max-active": 12,
    }


def overrides(name):
    options = settings()
    if name != "auth":
        del options["ingot.security.mutation-peer.base-url"]
    result = {"SPRING_APPLICATION_JSON": json.dumps(options, separators=(",", ":")),
              "DRUID_WEB_STAT_ENABLED": "false",
              "MYSQL_SERVER_PREP_STMTS": "true", "MYSQL_PREP_STMT_CACHE_SIZE": "96",
              "MYSQL_PREP_STMT_SQL_LIMIT": "8192"}
    result.update(SERVER_SSL_ENABLED="true", SERVER_SSL_KEY_STORE_TYPE="PKCS12",
                  SERVER_SSL_KEY_STORE="file:/etc/ingot/fc1/server.p12",
                  SERVER_SSL_KEY_STORE_PASSWORD="${FC1_" + name.upper() + "_STORE_PASSWORD:?provide store password}",
                  JAVA_TOOL_OPTIONS=TRUST)
    if name in ("auth", "file"):
        result.update(FC1_ENABLED="true", FC1_KEY_STORE="/etc/ingot/fc1/server.p12",
                      FC1_TRUST_STORE="/etc/ingot/fc1/trust.p12",
                      FC1_CONTROL_PORT="5543" if name == "auth" else "5544",
                      FC1_PEER_SHA256="${FC1_" + name.upper() + "_PEER_SHA256:?provide peer certificate fingerprint}",
                      FC1_STORE_PASSWORD="${FC1_" + name.upper() + "_STORE_PASSWORD:?provide store password}",
                      FILE_ENTRY_AUTHORITY_HMAC_KEY="${FILE_ENTRY_AUTHORITY_HMAC_KEY:?provide dedicated file-entry HMAC}")
    if name == "file":
        result.update(FC1_AUTH_ORIGIN="https://ingot-file-auth:5543", FC1_DATA_PORT="5545",
                      FC1_APP_CLIENTS="${FC1_APP_CLIENTS:-}")
        result.update(MYSQL_HOST="${FILE_MYSQL_HOST:?provide dedicated File DB host}",
                      MYSQL_PORT="${FILE_MYSQL_PORT:-3306}", FC1_IAM_ORIGIN=origin("iam"),
                      FC1_MEMBER_ORIGIN=origin("member"))
    if name in ("iam", "member"):
        result["FC1_FILE_ORIGIN"] = origin("file")
    return result


def cpu_plan(business, files):
    if business is None and files is None:
        return None
    if not all(isinstance(v, str) and re.fullmatch(r"[0-9]+(,[0-9]+)*", v)
               for v in (business, files)):
        raise ValueError("同时指定业务与文件 CPU 编号，以逗号分隔")
    numbers = [int(v) for group in (business, files) for v in group.split(",")]
    if len(set(numbers)) != len(numbers):
        raise ValueError("CPU 组内或组间重叠")
    return business, files


def placement(name, plan):
    return plan[1] if name in {node(service) for service in PORTS} else plan[0]


def generate(plan=None):
    config = yaml.safe_load((HERE / "docker-compose.standalone.yml").read_text())
    services = config["services"]
    for name in PORTS:
        template = services["ingot-" + name]
        spec = deepcopy(template)
        spec.pop("ports", None)
        spec["healthcheck"]["test"] = health_probe(name)
        spec["environment"] = [v for v in template["environment"]
                               if not v.startswith(("VIRTUAL_", "LETSENCRYPT_"))]
        spec["environment"] += [f"{k}={v}" for k, v in overrides(name).items()]
        spec["volumes"] = [v for v in template["volumes"] if not v.endswith(":/ingot-data")]
        spec["volumes"].append("${FILE_POOL_VOLUME:?provide private volume}/" + name + ":/ingot-data")
        spec["volumes"].append("${FC1_TLS_ROOT:?provide service TLS directory}/" + name + ":/etc/ingot/fc1:ro")
        # 业务回调仅挂公有信任材料，绝不能挂文件池的私钥。
        consumers = [spec]
        if name in ("iam", "member"):
            template["environment"] += ["JAVA_TOOL_OPTIONS=" + TRUST, "FC1_FILE_ORIGIN=" + origin("file")]
            consumers.append(template)
        for consumer in consumers:
            consumer["volumes"].append("${FC1_TLS_ROOT:?provide service TLS directory}/ca:/etc/ingot/ca:ro")
        services[node(name)] = spec
    services["ingot-auth"]["environment"].append("FC1_ENABLED=false")
    # 业务 Gateway 无文件路由。即使有人错误地将私有入口指向业务池，也不能承接传输。
    services["ingot-gateway"]["environment"].append("FC1_ENABLED=false")
    if plan:
        for name, service in services.items():
            service["cpuset"] = placement(name, plan)
    return config


def validate(config, plan=None):
    services = config["services"]
    if plan or any(v.get("cpuset") for v in services.values()):
        if not plan or any(v.get("cpuset") != placement(k, plan) for k, v in services.items()):
            raise ValueError("实际 CPU 绑定与指定分区不符，检查时须传入生成时的两组 CPU")

    def env(name):
        return services[name]["environment"]

    if node("gateway") in services or env("ingot-auth").get("FC1_ENABLED") != "false":
        raise ValueError("文件池不允许额外文件 Gateway 或业务 Auth 上的文件专用监听")
    if env("ingot-gateway").get("FC1_ENABLED") != "false":
        raise ValueError("业务入口未关闭文件路由")
    mounts = {}
    for key, service in services.items():
        paths = [volume["source"] for volume in service.get("volumes", []) if volume["target"] == "/ingot-data"]
        if len(paths) != 1:
            raise ValueError("缺少持久卷 " + key)
        mounts[key] = paths[0]
    for name in PORTS:
        path = Path(mounts[node(name)])
        for other, source in mounts.items():
            if other != node(name) and (path.is_relative_to(source) or Path(source).is_relative_to(path)):
                raise ValueError("文件卷复用")
    for name in PORTS:
        service = services[node(name)]
        values = service["environment"]
        if (values.get("SERVER_PORT") != str(PORTS[name]) or service.get("command")
                or service.get("entrypoint") or values.get("JDK_JAVA_OPTIONS")):
            raise ValueError("文件实例存在未核验的端口或启动覆盖")
        health = service.get("healthcheck", {})
        if (values.get("MANAGEMENT_PORT") != str(PORTS[name] + 1000) or health.get("disable")
                or health.get("test") != health_probe(name)
                or values.get("MANAGEMENT_SERVER_SSL_ENABLED", "true") != "true"):
            raise ValueError("文件池本机 HTTPS 健康探测配置不匹配 " + name)
        if (service.get("ports") or service.get("network_mode") or service.get("extra_hosts")
                or not service.get("cpus") or not service.get("mem_limit")
                or set(service.get("networks", {})) != {"extnet"}
                or any(values.get(k) for k in ("VIRTUAL_HOST", "LETSENCRYPT_HOST"))):
            raise ValueError("文件池禁止外部发布、宿主机网络或地址覆盖")
        if not values.get("SERVER_SSL_KEY_STORE_PASSWORD") or not any(
                v.get("read_only") and v["target"] == "/etc/ingot/fc1" for v in service["volumes"]):
            raise ValueError("文件池 HTTPS 证书或密码缺失")
        for key, expected in overrides(name).items():
            if not expected.startswith("$") and values.get(key) != expected:
                raise ValueError("文件池路由或发现不匹配 " + name + "/" + key)
        if name != "file" and service["image"] != services["ingot-" + name]["image"]:
            raise ValueError("实例版本不一致")
        if name in ("iam", "auth", "member"):
            for key in ("NACOS_SERVER_ADDR", "MYSQL_HOST", "MYSQL_PORT", "MYSQL_DATABASE", "IAM_DATABASE", "REDIS_HOST",
                        "REDIS_PORT", "REDIS_DATABASE", "NACOS_NAMESPACE", "NACOS_GROUP"):
                if values.get(key) != env("ingot-" + name).get(key):
                    raise ValueError("权威数据来源不一致 " + key)
    for name in [node(n) for n in PORTS] + ["ingot-iam", "ingot-member"]:
        if env(name).get("JAVA_TOOL_OPTIONS") != TRUST or not any(
                v.get("read_only") and v["target"] == "/etc/ingot/ca" for v in services[name]["volumes"]):
            raise ValueError("缺失受信内部 CA " + name)
    file = env(node("file"))
    if (file.get("FC1_ENABLED") != "true" or env(node("auth")).get("FC1_ENABLED") != "true"
            or any(env(node(n)).get("FC1_BUSINESS_ENABLED") != "true" for n in ("iam", "member", "file"))):
        raise ValueError("文件业务链未启用")
    proof = file.get("FC1_EDGE_SECRET", "")
    entry = file.get("FILE_ENTRY_AUTHORITY_HMAC_KEY", "")
    if (len(proof) < 32 or len(entry) < 44 or entry == proof
            or env(node("auth")).get("FILE_ENTRY_AUTHORITY_HMAC_KEY") != entry):
        raise ValueError("文件入口密钥缺失、复用或不一致")
    for name in ("auth", "file"):
        settings = env(node(name))
        if not re.fullmatch("[a-f0-9]{64}", settings.get("FC1_PEER_SHA256", "")) or not settings.get("FC1_STORE_PASSWORD"):
            raise ValueError("文件通道缺少对端证书或密钥库")
        if not any(v.get("read_only") and v["target"] == "/etc/ingot/fc1" for v in services[node(name)]["volumes"]):
            raise ValueError("文件通道缺少只读证书目录")
    for name in ("iam", "member", "file"):
        key = name.upper() + "_AUTHORITY_HMAC_KEY"
        value = env(node(name)).get(key)
        if not value or value != env(node("auth")).get(key) or value in (proof, entry):
            raise ValueError("会话核验密钥缺失、复用或不一致 " + name)
    for name in ("iam", "member"):
        business = env("ingot-" + name)
        if business.get("FC1_FILE_ORIGIN") != origin("file") or business.get("FC1_BUSINESS_ENABLED") != "true":
            raise ValueError("业务写入链未连接独立 File " + name)
    if not file.get("MYSQL_HOST") or file["MYSQL_HOST"].lower().rstrip(".") in {
            env("ingot-" + k).get("MYSQL_HOST", "mysql-db").lower().rstrip(".")
            for k in ("auth", "iam", "member", "security")}:
        raise ValueError("必须提供独立的文件数据库主机")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("output", type=Path)
    parser.add_argument("--check", action="store_true")
    parser.add_argument("--business-cpus")
    parser.add_argument("--file-cpus")
    args = parser.parse_args()
    plan = cpu_plan(args.business_cpus, args.file_cpus)
    if args.check:
        result = subprocess.run(["docker", "compose", "-f", str(args.output), "config", "--format", "json"],
                                capture_output=True, check=True)
        validate(json.loads(result.stdout), plan)
        print("FC1 独立实例配置通过，仍需核验实际连接、库实例和故障路由")
    else:
        with args.output.open("x") as out:
            yaml.safe_dump(generate(plan), out, sort_keys=False)
