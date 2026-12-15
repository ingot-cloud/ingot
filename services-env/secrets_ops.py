"""受管站点向导和单轮调度。策略签发、操作授权、节点回执和 h2 根分别由原身份负责。"""
import argparse
import json
import os
from pathlib import Path
import sys
import time
import uuid

try:
    import lifecycle as control
    from lifecycle import (DAY, LEASE, atomic, digest, identifier, kind, lock, private, public,
                           require, signed, verify)
    from lifecycle_delivery import deliver, project, renew_manifest
except ImportError:
    if __name__ == "__main__":
        sys.exit("请在受管工具的 Python 环境安装 cryptography 和 PyYAML。")
    raise


def now():
    return int(time.time())


def check_scope(scope, env):
    require(scope.startswith(env + ":") and os.environ.get("INGOT_TRUST_SCOPE", scope) == scope)
    expected = os.environ.get("INGOT_EXPECTED_INSTANCE")
    require(expected is None or scope == env + ":" + identifier(expected))


def read(path):
    return json.loads(private(path))


def identity():
    return control.Ed25519PrivateKey.from_private_bytes(private(Path(os.environ["INGOT_SIGNING_KEY"])))


def confirm(action, env):
    expected = action + " " + env
    if input(f"输入 {expected} 确认，其余取消 > ").strip() == expected:
        return True
    print("已取消。")
    return False


def choose(label, options):
    choices = sorted(options)
    require(choices)
    for number, item in enumerate(choices, 1):
        print(number, item)
    value = input(label + " > ").strip()
    if value.isdecimal() and 0 < int(value) <= len(choices):
        return choices[int(value) - 1]
    require(value in choices)
    return value


def describe(plan):
    print(plan["scope"], plan["action"], plan["purpose"], plan["old"], "→", plan.get("new", "立即禁用"),
          plan["suite"], "修订", plan["revision"], "凭据记录", plan["evidence"])
    for field in ("until", "generation", "limit", "expires"):
        if field in plan:
            print(field, plan[field])


def draft(site, state, action, actor):
    choices = [name for name in state["rules"] if action == "revoke" or kind(name) not in {"index", "fieldindex"}]
    name = choose("选择用途", choices)
    rule, group = state["rules"][name], kind(name)
    old = rule["active"]
    if action == "revoke" or group == "jwt":
        old = identifier(input(f"核实实际旧版本 [{old}] > ").strip() or old)
    op = uuid.uuid4().hex
    plan = dict(id=op, scope=site["scope"], actor=actor, revision=state["revision"], action=action,
                purpose=name, old=old, suite=rule["used"].get(old, rule["suite"]), expires=now() + DAY,
                evidence=identifier(input("工单号，勿填秘密 > ").strip()))
    if action == "rotate":
        version = str(uuid.uuid4()) if group == "jwt" else "v-" + op[:12]
        plan["new"] = identifier(input(f"新版本 [{version}] > ").strip() or version)
        if group == "jwt":
            require(str(uuid.UUID(plan["new"])) == plan["new"])
        if group == "field":
            plan["suite"] = choose("选择字段加密套件", control.SUITES["field"])
        if group == "hmac":
            seconds = int(input("旧版重叠秒数 [3600] > ").strip() or 3600)
            plan.update(suite="HS256-v2", until=now() + seconds)
        if group == "ledger":
            limit = min(100, site["batchMax"])
            plan["limit"] = int(input(f"每批上限 [{limit}] > ").strip() or limit)
        if group == "h2":
            # 上次签发可能比策略中的世代更新，由独立签发记录给出实际值。
            generation = int(input("最后签发的清单世代 > "))
            require(generation >= rule["generation"])
            plan.update(generation=generation + 1, until=int(input("旧清单过期时间，Unix 秒 > ")) + 300)
    return plan


def folder(value):
    path = Path(value)
    require(path.is_absolute() and path.is_dir() and not path.is_symlink() and path.resolve() == path)
    return path


def separate(paths):
    for index, path in enumerate(paths):
        for other in paths[:index]:
            require(not path.is_relative_to(other) and not other.is_relative_to(path))


def ticket_name(plan, phase, node):
    return f'{identifier(plan["id"])}-{phase}-{identifier(node)}'


def acknowledge(env):
    """节点用独立信任锚核对签名工单。签名时重读，避免人工检查期间跨阶段或跨修订。"""
    scope, anchor = os.environ["INGOT_TRUST_SCOPE"], os.environ["INGOT_TRUST_ANCHOR"]
    check_scope(scope, env)
    node = identifier(os.environ["INGOT_SECRETS_NODE"])
    exchange = folder(os.environ["INGOT_SECRETS_EXCHANGE"])
    key = identity()

    def load(path):
        doc = verify(anchor, json.loads(path.read_bytes()))
        plan, phase = doc["plan"], doc["phase"]
        require(scope == plan["scope"] and scope.startswith(env + ":") and phase in {"prepare", "confirm"}
                and doc["node"] == node and doc["key"] == public(key)
                and plan["action"] in {"rotate", "revoke"} and doc["issued"] <= now() < doc["issued"] + LEASE
                and (phase == "confirm" or now() < plan["expires"])
                and path.name == ticket_name(plan, phase, node) + ".order.json")
        return plan, phase, doc["revision"]

    pending = {}
    for path in exchange.glob(f"*-{node}.order.json"):
        try:
            pending[path.name] = load(path)
        except Exception:
            continue
    if not pending:
        sys.exit("没有属于当前节点且签名、作用域和时效均有效的工单。")
    name = next(iter(pending)) if len(pending) == 1 else choose("选择工单", pending)
    plan, phase, revision = pending[name]
    describe(plan)
    checks = sorted(control.required_checks(plan, phase))
    print(node, phase, "修订", revision, "须实际验证", "、".join(checks))
    ref = identifier(input("已完成以上检查的证据编号，勿填秘密 > ").strip())
    if not confirm("ack", env):
        return
    require(load(exchange / name) == pending[name])
    proof = dict(actor=node, plan=digest(plan), phase=phase, revision=revision, time=now(), ref=ref, checks=checks)
    atomic(exchange / (ticket_name(plan, phase, node) + ".receipt.json"),
           dict(actor=node, signed=signed(key, proof)))
    print("已提交独立签名回执，等待签发端核验。")


class Station:
    """准备机只接收真实签名回执。未完成及独立复核操作不会因定时任务而自动发起。"""

    def __init__(self, env):
        self.env = env
        self.home = folder(os.environ["INGOT_SECRETS_HOME"])
        self.pin = folder(os.environ["INGOT_SECRETS_CHECKPOINT"])
        self.site, self.key = control.authority(self.home, self.pin, env)
        check_scope(self.site["scope"], env)
        require(os.environ.get("INGOT_TRUST_ANCHOR", self.site["anchor"]) == self.site["anchor"])
        self.settings = self.home / "automation.json"

    def state(self):
        return control.snapshot(self.home, self.pin, self.site, now())

    def execute(self, action, **data):
        return control.execute(self.home, self.pin, self.env, action, data)

    def summary(self, history=False):
        seal, state = self.state()
        print(self.site["scope"], "策略修订", state["revision"], "签发租约剩余",
              max(0, seal["issued"] + LEASE - now()), "秒，节点投递及业务状态另验")
        for op, record in state["operations"].items():
            if history or record["phase"] not in control.TERMINAL:
                plan = record["plan"]
                print(op, plan["action"], plan["purpose"], record["phase"],
                      "缺回执", ",".join(control.required(self.site, record)) or "无")
        return state

    def configure(self):
        print("仅设置受控交换目录和节点投递目标，调度由站点启用。")
        exchange = folder(input("签名工单及回执的独立交换目录 > ").strip())
        targets = {}
        paths = [self.home, self.pin, exchange]
        for node, entry in self.site["deploy"].items():
            target = folder(input(f"{identifier(node)} 专用公开策略目录 > ").strip())
            paths.append(target)
            image = choose("选择实际部署镜像", entry["images"])
            targets[node] = dict(folder=str(target), image=image)
        separate(paths)
        if confirm("configure", self.env):
            atomic(self.settings, dict(site=digest(self.site), exchange=str(exchange), targets=targets))
            print("已保存。请运行一次 sync 后接入站点调度。")

    def start(self, action):
        state = self.state()[1]
        key = identity()
        actor, = [name for name in self.site["operators"] if self.site["keys"][name] == public(key)]
        plan = draft(self.site, state, action, actor)
        describe(plan)
        print("操作人", actor, "涉及节点", ", ".join(self.site["rules"][plan["purpose"]]["nodes"]))
        if action == "revoke":
            print("吊销会立即推进策略并中止冲突计划，可能造成服务不可用，仍须验证拒绝或完成隔离。")
        if not confirm(action, self.env):
            return
        self.execute("plan", actor=actor, signed=signed(key, plan))
        print("已登记操作", plan["id"])
        self.execute(action, id=plan["id"])
        self.follow()

    def history(self):
        state = self.summary(True)
        open_ops = {op: r for op, r in state["operations"].items()
                    if r["plan"]["action"] in {"rotate", "revoke"} and r["phase"] not in control.TERMINAL}
        if not open_ops:
            return
        op = input("续办操作编号，回车返回 > ").strip()
        if not op:
            return
        record = open_ops[op]
        describe(record["plan"])
        if record["phase"] == "planned":
            action = record["plan"]["action"]
            if not confirm(action, self.env):
                return
            self.execute(action, id=op)
        elif not confirm("sync", self.env):
            return
        self.follow()

    def follow(self):
        if self.settings.exists():
            self.sync()
        else:
            self.summary()
            print("尚未配置自动投递。请立刻按原流程投递并收集回执，或配置站点并执行 sync。")

    def exchange(self, directory, targets):
        errors = 0
        for op, record in self.state()[1]["operations"].items():
            phase, plan = record["phase"], record["plan"]
            if plan["action"] not in {"rotate", "revoke"} or phase not in {"prepare", "confirm"}:
                continue
            if phase == "prepare":
                nodes = set(self.site["rules"][plan["purpose"]]["nodes"])
                ability = plan["purpose"] + "/" + plan["suite"]
                if (now() >= min(plan["expires"], plan.get("until", plan["expires"]))
                        or any(ability not in self.site["deploy"][n]["images"].get(targets[n]["image"], [])
                               for n in nodes.intersection(targets))):
                    errors += 1
                    print("计划超时或镜像未获新套件准入，暂停切换", op)
                    continue
            for node in control.required(self.site, record):
                path = directory / (ticket_name(plan, phase, node) + ".receipt.json")
                if not path.exists():
                    continue
                try:
                    require(path.is_file() and not path.is_symlink() and path.stat().st_size <= 65536)
                    item = json.loads(path.read_bytes())
                    require(item["actor"] == node)
                    self.execute("resume", id=op, receipts=[item])
                except Exception:
                    errors += 1
                    print("回执未接受，请核对身份、阶段、时间及实际验证", op, node)
        return errors

    def orders(self, directory, state, issued):
        for record in state["operations"].values():
            plan, phase = record["plan"], record["phase"]
            if plan["action"] not in {"rotate", "revoke"}:
                continue
            for node in self.site["rules"][plan["purpose"]]["nodes"]:
                for stage in ("prepare", "confirm"):
                    if stage != phase or node not in control.required(self.site, record):
                        (directory / (ticket_name(plan, stage, node) + ".order.json")).unlink(missing_ok=True)
            for node in control.required(self.site, record):
                order = dict(plan=plan, node=node, key=self.site["keys"][node], phase=phase,
                             revision=state["revision"], issued=issued)
                atomic(directory / (ticket_name(plan, phase, node) + ".order.json"), signed(self.key, order))

    def sync(self):
        with lock(self.home / "sync.lock"):
            config = read(self.settings)
            targets = config["targets"]
            require(config["site"] == digest(self.site) and set(targets) == set(self.site["deploy"]))
            paths = [self.home, self.pin, Path(config["exchange"]), *(Path(t["folder"]) for t in targets.values())]
            separate(paths)
            errors = 0
            try:
                errors += self.exchange(folder(config["exchange"]), targets)
            except Exception:
                errors += 1
                print("交换目录不可用，请核对回执。")
            self.execute("publish")
            envelope = read(self.home / "policy.json")
            seal = json.loads((self.pin / "latest.json").read_bytes())
            # 先向所有现有节点投递短租约，旧镜像不兼容或活动版本已吊销也不能阻止通知。
            delivered = set()
            for node, target in targets.items():
                try:
                    deliver(self.site, envelope, seal, node, folder(target["folder"]), now())
                    delivered.add(node)
                except Exception:
                    errors += 1
                    print("投递失败，须立即检查或隔离", node)
            for node, target in targets.items():
                try:
                    require(node in delivered)
                    overlay = project(self.site, envelope, seal, node, target["image"],
                                      folder(target["folder"]), now(), publish=False)
                    atomic(self.home / ("overlay-" + identifier(node) + ".json"), overlay)
                except Exception:
                    errors += 1
                    print("部署检查未通过，禁止复用旧覆盖文件", node)
            try:
                current, state = self.state()
                require(current == verify(self.site["anchor"], seal))
                self.orders(folder(config["exchange"]), state, current["issued"])
            except Exception:
                errors += 1
                print("工单未全部生成，请重新同步。")
            self.summary()
            require(not errors)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=["summary", "history", "configure", "rotate", "revoke", "sync",
                                            "ack", "manifest", "renew"])
    parser.add_argument("--env", required=True, choices=["dev", "test", "prod"])
    args = parser.parse_args()
    action, env = args.action, args.env
    if action == "ack":
        acknowledge(env)
    elif action in {"manifest", "renew"}:
        config = read(Path(os.environ["INGOT_H2_CONFIG"]))
        site = read(Path(config["site"]))
        check_scope(site["scope"], env)
        require(os.environ.get("INGOT_TRUST_ANCHOR", site["anchor"]) == site["anchor"])
        if action == "manifest":
            print("仅续签原根和原活动版本", site["scope"])
        if action == "renew" or confirm("renew", env):
            state = renew_manifest(config, env, scheduled=action == "renew")
            if state:
                print("已签发 h2 清单，世代", state["generation"], "请按原流程交付公开清单并复验。")
            else:
                print("尚未到期，无需续签。")
    else:
        station = Station(env)
        if action in {"rotate", "revoke"}:
            station.start(action)
        elif action == "sync":
            station.sync()
        elif action == "configure":
            station.configure()
        elif action == "history":
            station.history()
        else:
            station.summary()


if __name__ == "__main__":
    try:
        main()
    except (EOFError, KeyboardInterrupt):
        sys.exit("已取消输入，已登记操作可在历史中查看。")
    except Exception:
        sys.exit("操作未完成，请核对站点配置、独立身份、检查点、工单和投递结果。")
