"""Direct Linux Swarm deployment. Never print rendered configuration or join credentials."""
import argparse
from dataclasses import replace
import getpass
import ipaddress
import json
from pathlib import Path
import re
import subprocess
import sys
import time
import warnings

from swarm_capacity import check_capacity, current_demand, rendered_demand
from runtime_env import HERE, Problem, deployment_env, require

STACK = "ingot"
NETWORK = "ingot-overlay"
DEFAULT_COMPOSE = HERE / "docker-compose.yml"


def query(*args, env=None, cwd=None, source=None, timeout=180):
    """Capture sensitive Docker output. Error messages deliberately omit arguments and payloads."""
    result = subprocess.run(["docker", *args], env=env, cwd=cwd, input=source,
                            stdin=subprocess.DEVNULL if source is None else None,
                            capture_output=True, text=True, timeout=timeout)
    require(result.returncode == 0, f"docker {' '.join(args[:2])} 失败，请核对 Docker 上下文、权限及输入")
    return result.stdout.strip()


def swarm():
    info = json.loads(query("info", "--format", "{{json .Swarm}}"))
    require(isinstance(info, dict) and info.get("LocalNodeState") in ("active", "inactive"),
            "Swarm 状态不可用，请检查节点")
    return info


def manager():
    info = swarm()
    require(info["LocalNodeState"] == "active" and info.get("ControlAvailable") is True,
            "请在已加入 Swarm 的 Manager 上执行")


def address(value):
    try:
        ip = ipaddress.ip_address(value)
    except ValueError:
        raise Problem("请显式提供内网或 VPN 接口的 IP 地址") from None
    require(not (ip.is_unspecified or ip.is_multicast or ip.is_loopback or ip.is_link_local),
            "请选择节点间可达的内网或 VPN 地址")
    return str(ip)


def endpoint(host, port):
    ip = address(host)
    require(port.isascii() and port.isdigit() and 0 < int(port) <= 65535, "请核对 Manager 端口")
    return f"[{ip}]:{port}" if ":" in ip else f"{ip}:{port}"


def join_token():
    if sys.stdin.isatty():
        with warnings.catch_warnings():
            warnings.simplefilter("error", getpass.GetPassWarning)
            try:
                token = getpass.getpass("请输入 Worker 加入令牌（隐藏输入） ")
            except getpass.GetPassWarning:
                raise Problem("终端无法隐藏输入，请改用受保护的标准输入") from None
    else:
        token = sys.stdin.readline(1024).rstrip("\r\n")
    require(re.fullmatch(r"SWMTKN-[a-zA-Z0-9-]{1,1000}", token),
            "请仅通过隐藏输入或标准输入提供 Worker 令牌")
    return token


def init_node(args):
    local = address(args.local_ip)
    data = address(args.data_ip) if args.data_ip else local
    flags = ["--listen-addr", endpoint(local, "2377"), "--advertise-addr", local, "--data-path-addr", data]
    require(swarm()["LocalNodeState"] == "inactive", "节点已在 Swarm 中，请先核对现有集群和角色")
    if args.command == "init-manager":
        query("swarm", "init", *flags)
        manager()
        print("Manager 已初始化。请通过受控通道单独获取并交付 Worker 令牌。")
    else:
        match = re.fullmatch(r"(?:\[([^\]]+)\]|([^:]+)):([0-9]+)", args.manager)
        require(match, "请提供 Manager 的 IP:端口，IPv6 地址需使用方括号")
        target = endpoint(match[1] or match[2], match[3])
        query("swarm", "join", *flags, "--token", join_token(), target)
        info = swarm()
        require(info["LocalNodeState"] == "active" and info.get("ControlAvailable") is False,
                "加入后的角色不是预期的 Worker，请在 Manager 核对节点和令牌类型，脚本不会强制退群")
        print("已加入 Swarm，请在 Manager 核对 Worker 状态。")


def network_id():
    # Names can collide across scopes. Never infer absence from a failed inspect.
    rows = query("network", "ls", "--no-trunc", "--format", "{{.ID}} {{.Name}}")
    ids = []
    for row in rows.splitlines():
        identifier, name = row.split(maxsplit=1)
        if name == NETWORK:
            ids.append(identifier)
    require(len(ids) <= 1, f"{NETWORK} 存在同名网络，请先人工核对")
    return ids[0] if ids else None


def network(*, create=False, subnet=None):
    if subnet is not None:
        try:
            subnet = str(ipaddress.ip_network(subnet))
        except ValueError:
            raise Problem("请提供有效的 Overlay 子网 CIDR，例如 10.30.0.0/24") from None
    identifier = network_id()
    if not identifier:
        require(create, f"缺少 {NETWORK}，请在 Manager 执行 ./ingot-overlay.sh")
        flags = ["--subnet", subnet] if subnet else []
        created = query("network", "create", "--driver", "overlay", "--opt", "encrypted", *flags, NETWORK)
        identifier = network_id()
        require(identifier and identifier == created, "建网后无法确认网络身份，请检查并发操作和 Docker 权限")
    info = json.loads(query("network", "inspect", "--format", "{{json .}}", identifier))
    require(info.get("Id") == identifier and info.get("Name") == NETWORK and info.get("Driver") == "overlay"
            and info.get("Scope") == "swarm" and not info.get("Ingress") and not info.get("ConfigOnly"),
            f"{NETWORK} 必须是普通 Swarm Overlay，已停止且未删除网络")
    require(encrypted(info),
            f"{NETWORK} 未启用加密，已停止。请按 README 的迁移步骤处理，禁止直接删除在用网络")
    if subnet:
        require(any(item.get("Subnet") == subnet for item in info["IPAM"]["Config"]),
                f"{NETWORK} 与指定网段不符，保留原网络")
    print(f"{NETWORK} 已确认启用加密（{identifier[:12]}）", flush=True)
    return identifier


def verify_ingress():
    # A customized routing mesh need not be named "ingress". Check the actual flag.
    ids = query("network", "ls", "--no-trunc", "-q", "--filter", "scope=swarm").split()
    require(ids, "找不到 Swarm ingress，请检查入口配置")
    rows = query("network", "inspect", "--format", "{{if .Ingress}}{{json .}}{{end}}", *ids)
    meshes = [json.loads(line) for line in rows.splitlines() if line.strip()]
    require(len(meshes) == 1, "无法唯一确认 Swarm ingress，已停止")
    mesh = meshes[0]
    require(mesh.get("Id") in ids and mesh.get("Ingress") is True and mesh.get("Scope") == "swarm"
            and mesh.get("Driver") == "overlay" and not mesh.get("ConfigOnly") and encrypted(mesh),
            "Gateway 发布要求已加密的 Swarm ingress，请核对入口或改用 --internal-gateway 和内网反代")
    # Manager can see the new network object before the routing mesh actually joins it.
    statuses = query("node", "ls", "--format", "{{.Status}}").splitlines()
    ready = sum(state.lower() == "ready" for state in statuses)
    peers = {peer.get("IP") for peer in mesh.get("Peers") or [] if peer.get("IP")}
    require(ready >= 2 and len(peers) >= ready and mesh.get("Containers", {}).get(mesh["Name"] + "-sbox"),
            "ingress 成员尚未就绪，请核对 Manager 端点、各节点 Peers 与实际入口连通性")
    print("已确认路由网格启用加密，请另行保护入口 TLS 及反代链路。")


def encrypted(info):
    # Docker represents a bare --opt encrypted as an empty string.
    value = (info.get("Options") or {}).get("encrypted")
    return value in ("", "true") or value is True


def verify_ports(name, ports):
    for port in ports or ():
        require(name == "ingot-gateway", f"{name} 不允许发布内部服务端口")
        require(isinstance(port, dict) and port.get("mode", port.get("PublishMode")) == "ingress"
                and port.get("target", port.get("TargetPort")) == 7980
                and port.get("protocol", port.get("Protocol", "tcp")) == "tcp",
                "Gateway 仅允许通过 ingress 发布业务端口 7980/tcp")


def verify_rollout(name, update, rollback, health):
    for policy in (update or {}, rollback or {}):
        require(policy.get("order", policy.get("Order", "stop-first")) == "stop-first"
                and policy.get("parallelism", policy.get("Parallelism", 1)) == 1,
                f"{name} 必须逐槽 stop-first 更新与回滚，避免 spool 锁冲突")
    test = (health or {}).get("test") or (health or {}).get("Test")
    require(test and test[0] != "NONE" and not health.get("disable"), f"{name} 需要启用健康检查")


def verify_spool(name, demand, env):
    if demand.replicas < 2:
        return
    directory = env.get("SECURITY_EVENT_SPOOL_DIRECTORY")
    if name == "ingot-bff":
        directory = env.get("BFF_SECURITY_SPOOL_DIRECTORY", directory)
    if directory is not None:
        require(re.search(r"{{\s*\.Task\.Slot\s*}}", directory),
                f"{name} 的多副本 spool 目录必须按 Task.Slot 隔离")


def yaml_model(text):
    try:
        import yaml
    except ImportError:
        raise Problem("Swarm 编排检查需要 PyYAML，请使用已安装 PyYAML 的 Python 环境") from None
    try:
        return yaml, yaml.safe_load(text)
    except yaml.YAMLError:
        raise Problem("无法读取 Docker 渲染的编排，请核对模板和插值") from None


def check_model(rendered):
    _, model = yaml_model(rendered)
    services = model.get("services")
    require(isinstance(services, dict) and services, "编排中没有服务")
    demands = {}
    for name, service in services.items():
        bindings = service.get("networks") or {}
        require(isinstance(bindings, (dict, list)) and len(bindings) == 1,
                f"{name} 必须只接入 {NETWORK} 业务网络")
        config = model.get("networks", {}).get(next(iter(bindings))) or {}
        require(config.get("external") is True and config.get("name") == NETWORK,
                f"{name} 必须引用外部网络 {NETWORK}")
        image = service.get("image", "")
        require(image and not image.startswith("/") and not image.endswith(":") and "CHANGE_ME" not in image,
                f"{name} 镜像不完整，请核对仓库和版本")
        verify_ports(name, service.get("ports"))
        config = service.get("deploy") or {}
        verify_rollout(name, config.get("update_config"), config.get("rollback_config"), service.get("healthcheck"))
        demand = rendered_demand(config)
        verify_spool(name, demand, service.get("environment") or {})
        demands[service_name(name)] = demand
    print(f"已检查 {len(services)} 个服务的镜像、滚动策略及网络引用。")
    return demands, any(service.get("ports") for service in services.values())


def precheck(source, internal_gateway, *, env=None, cwd=None):
    rendered = query("stack", "config", "-c", "-", source=source, env=env, cwd=cwd)
    demands, published = check_model(rendered)
    require(not (published and internal_gateway), "内网入口仍存在已发布端口")
    manager()
    check_capacity(query, STACK, demands)
    if published:
        verify_ingress()
    elif service_name("ingot-gateway") in demands:
        print("Gateway 不发布端口，请在加密业务网上配置可信 HTTPS 反代。")
    return demands


def private_gateway(service):
    """取消 Gateway 的公网发布与自动代理注册，保留内部容器 DNS。"""
    service.pop("ports", None)
    service["environment"] = [v for v in service.get("environment", [])
                              if not v.startswith(("VIRTUAL_", "LETSENCRYPT_", "ACME_HOST="))]
    settings = service.get("deploy", {})
    if "labels" in settings:
        settings["labels"] = [v for v in settings["labels"] if not v.startswith("traefik.")]


def deploy(template, *, submit, internal_gateway=False):
    template = template.resolve()
    with deployment_env(template, "stack") as (env, source):
        if internal_gateway:
            # Modify only the unexpanded template. Never reinterpret rendered values or secrets.
            yaml, model = yaml_model(source)
            require("ingot-gateway" in model["services"], "编排未包含 Gateway")
            private_gateway(model["services"]["ingot-gateway"])
            source = yaml.safe_dump(model, sort_keys=False, allow_unicode=True)
        demands = precheck(source, internal_gateway, env=env, cwd=template.parent)
        managed = query("service", "ls", "--filter", "label=com.docker.stack.namespace=" + STACK,
                        "--filter", "label=io.ingot.direct.owner", "--format", "{{.Name}}")
        require(not managed, "当前堆栈由加密交付管理，请使用 --release-dir，禁止降级到外置路径")
        network(create=submit)
        if submit:
            query("stack", "deploy", "-c", "-", "--detach=true", STACK, source=source, env=env, cwd=template.parent)
            wait_ready(demands)
        else:
            print("Swarm 部署预检通过，未更改集群。")


def service_name(value):
    name = value if value.startswith(STACK + "_") else STACK + "_" + value
    require(re.fullmatch(r"ingot_[a-zA-Z0-9][a-zA-Z0-9_.-]*", name), "请指定有效的 ingot 服务名")
    return name


def pending_services(demands, restart):
    """按目标任务判断，避免堆栈汇总仍把失联节点的旧任务计为运行中。"""
    services = query("service", "inspect", "--format",
                     '{{.ID}} {{.Spec.Name}} {{index .Spec.Labels "com.docker.stack.namespace"}} '
                     '{{.Spec.Mode.Replicated.Replicas}} {{if .UpdateStatus}}{{.UpdateStatus.State}}{{else}}idle{{end}}',
                     *demands)
    names, pending = {}, set()
    for row in services.splitlines():
        identifier, name, stack, count, state = row.split()
        require(name in demands and stack == STACK and identifier not in names, "服务归属发生变化，请重新核对")
        names[identifier] = name
        require(state in ("idle", "updating", "completed"),
                f"{name} 更新暂停、回滚或状态异常，已停止，请核对 status")
        if state == "updating" or (restart and state != "completed") or int(count) != demands[name].replicas:
            pending.add(name)
    require(set(names.values()) == set(demands), "服务清单发生变化，请重新核对")
    if pending:
        return sorted(pending)

    # 同一槽位可能同时有新旧任务。仅采集任务状态，不输出可能带运行凭据的完整规格。
    tasks = sorted(set(query("service", "ps", "--no-trunc", "-q", *names).split()))
    nodes = query("node", "ls", "--format", "{{.ID}} {{.Status}}")
    ready = {node for node, state in map(str.split, nodes.splitlines()) if state == "Ready"}
    slots = {name: set() for name in demands}
    for start in range(0, len(tasks), 100):
        batch = tasks[start:start + 100]
        rows = query("inspect", "--type", "task", "--format",
                     "{{.ServiceID}} {{.Slot}} {{.DesiredState}} {{.Status.State}} {{if .NodeID}}{{.NodeID}}{{else}}-{{end}}",
                     *batch).splitlines()
        require(len(rows) == len(batch), "任务清单发生变化，请重新核对")
        for row in rows:
            service, slot, desired, actual, node = row.split()
            name = names[service]
            if desired != "running":
                # 缩容时仍须等待在线节点上的旧任务退出，包括缩到零。
                if actual == "running" and node in ready:
                    pending.add(name)
                continue
            if node not in ready or actual != "running" or slot in slots[name]:
                pending.add(name)
            slots[name].add(slot)
    pending.update(name for name, demand in demands.items() if len(slots[name]) != demand.replicas)
    return sorted(pending)


def wait_ready(demands, *, restart=False, timeout=900):
    deadline = time.monotonic() + timeout
    print("等待 Swarm 副本收敛…", flush=True)
    while True:
        pending = pending_services(demands, restart)
        if not pending:
            print("目标副本已收敛，请另行验证业务可用性。")
            return
        require(timeout, "当前副本尚未就绪，已停止后续操作，请核对 " + "、".join(pending))
        require(time.monotonic() < deadline, "等待超时，已停止后续操作，请核对 " + "、".join(pending))
        time.sleep(2)


def maintain(args):
    identifier = network()
    names = query("stack", "services", STACK, "--format", "{{.Name}}").splitlines()
    require(names, "未找到 ingot 服务，请先部署")
    if args.command == "scale":
        require(re.fullmatch("[0-9]+", args.replicas), "副本数必须是非负整数")
        target = service_name(args.service)
        require(target in names, "服务不属于 ingot 堆栈")
    # Verify the whole stack even when only one service will be scaled.
    demands = {}
    published = False
    for name in names:
        require(service_name(name) == name, "堆栈服务名不符合预期")
        spec = json.loads(query("service", "inspect", "--format", "{{json .Spec}}", name))
        task = spec["TaskTemplate"]
        bindings = task.get("Networks")
        require(isinstance(bindings, list) and len(bindings) == 1 and bindings[0].get("Target") == identifier,
                f"{name} 的实际网络与 {NETWORK} 不符，请先核对部署")
        ports = (spec.get("EndpointSpec") or {}).get("Ports")
        verify_ports(name[len(STACK) + 1:], ports)
        published |= bool(ports)
        verify_rollout(name, spec.get("UpdateConfig"), spec.get("RollbackConfig"),
                       task["ContainerSpec"].get("Healthcheck"))
        demand = current_demand(spec)
        if args.command == "scale" and name == target:
            demand = replace(demand, replicas=int(args.replicas))
        env = dict(item.split("=", 1) for item in task["ContainerSpec"].get("Env") or [] if "=" in item)
        verify_spool(name[len(STACK) + 1:], demand, env)
        demands[name] = demand
    if published:
        verify_ingress()
    check_capacity(query, STACK, demands)
    if args.command == "scale":
        query("service", "scale", "--detach=true", f"{target}={args.replicas}")
        wait_ready({target: demands[target]})
    else:
        # Do not take a remaining serving replica down on an already degraded stack.
        wait_ready(demands, timeout=0)
        for name in names:
            print(f"滚动重启 {name}", flush=True)
            query("service", "update", "--force", "--detach=true", name)
            wait_ready({name: demands[name]}, restart=True)


class Parser(argparse.ArgumentParser):
    def error(self, message):
        # argparse otherwise echoes unrecognized arguments, which can include old join commands.
        self.exit(2, "参数错误，请运行 swarm-deploy.sh --help。加入令牌只能通过隐藏输入或标准输入提供。\n")


def main():
    parser = Parser(prog="swarm-deploy.sh", description="Ingot Linux Swarm 部署。先选择可信内网或 VPN 地址。")
    parser.epilog = "加密交付可用 check/deploy --release-dir 目录 --identity 私钥路径，另见 README。"
    sub = parser.add_subparsers(dest="command")
    for name, desc in (("init-manager", "初始化 Manager"), ("init-worker", "加入 Worker，令牌从标准输入读取")):
        command = sub.add_parser(name, help=desc)
        if name == "init-worker":
            command.add_argument("manager", metavar="MANAGER_IP:PORT")
        command.add_argument("local_ip", metavar="LOCAL_IP")
        command.add_argument("data_ip", metavar="DATA_IP", nargs="?", help="可选数据地址，默认为本机管理地址")
    sub.add_parser("network", help="创建或核对加密网络").add_argument("--subnet", help="可选 CIDR")
    for name, desc in (("check", "只读检查集群、网络和编排"), ("deploy", "部署或按编排更新服务")):
        command = sub.add_parser(name, help=desc)
        command.add_argument("template", type=Path, nargs="?", default=DEFAULT_COMPOSE)
        command.add_argument("--internal-gateway", action="store_true", help="取消 Gateway 端口发布，仅经加密业务网反代")
    sub.add_parser("update", help="按现有服务规格滚动重启，不切换镜像版本")
    scale = sub.add_parser("scale", help="调整服务副本数")
    scale.add_argument("service")
    scale.add_argument("replicas")
    sub.add_parser("status", help="查看堆栈和任务状态")
    sub.add_parser("logs", help="查看指定服务日志").add_argument("service")
    sub.add_parser("stop", help="确认后移除堆栈，保留业务网络")
    sub.add_parser("leave", help="确认后退出 Worker，拒绝强制移除 Manager")
    sub.add_parser("help", help="查看使用说明")
    args = parser.parse_args()
    command = args.command
    if command in (None, "help"):
        parser.print_help()
    elif command in ("init-manager", "init-worker"):
        init_node(args)
    elif command in ("check", "deploy"):
        deploy(args.template, submit=command == "deploy", internal_gateway=args.internal_gateway)
    elif command == "leave":
        info = swarm()
        require(info["LocalNodeState"] == "active" and info.get("ControlAvailable") is False,
                "仅允许 Worker 安全离群，Manager 请先按集群维护方案处理")
        if input("确认当前 Worker 已排空并退出集群？[y/N] ").lower() == "y":
            query("swarm", "leave")
            print("Worker 已离群")
    else:
        manager()
        if command == "network":
            network(create=True, subnet=args.subnet)
        elif command in ("update", "scale"):
            maintain(args)
        elif command == "status":
            print(query("stack", "services", STACK))
            print(query("stack", "ps", STACK, "--no-trunc"))
        elif command == "logs":
            return subprocess.call(["docker", "service", "logs", "-f", "--tail", "100", service_name(args.service)])
        elif command == "stop" and input("确认移除 ingot 堆栈？[y/N] ").lower() == "y":
            query("stack", "rm", STACK)
            print("已提交移除请求，保留业务网络。")


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Problem as exc:
        sys.exit(str(exc))
    except (EOFError, KeyboardInterrupt):
        sys.exit("操作中断，请核对实际集群状态")
    except subprocess.TimeoutExpired:
        sys.exit("Docker 操作超时，请核对实际集群状态")
    except (OSError, ValueError, KeyError, TypeError, AttributeError, IndexError):
        sys.exit("请核对 Docker CLI、集群状态、编排和运行文件，已停止后续操作")
