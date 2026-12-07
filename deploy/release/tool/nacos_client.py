"""Nacos 3 管理 API。写入仅在已授权的独占窗口复查原值后进行。"""
import json
from pathlib import Path
from urllib.error import HTTPError
from urllib.parse import urlencode, urlsplit
from urllib.request import Request, ProxyHandler, HTTPRedirectHandler, build_opener

from materials import digest, key, need, Invalid, Unavailable, write
from database import credential


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


class Configs:
    def __init__(self, req, env):
        self.req = req
        addr = env["NACOS_SERVER_ADDR"].split(",")[0].strip()
        url = urlsplit(addr if "://" in addr else "http://" + addr)
        need(
            url.scheme in ("http", "https")
            and url.hostname
            and not url.username
            and not url.password
            and not url.query
            and not url.fragment
            and url.path in ("", "/", "/nacos"),
            "Nacos 地址无效",
        )
        self.base = f"{url.scheme}://{url.netloc}/nacos/v3/"
        self.namespace = env.get("NACOS_NAMESPACE", "ingot")
        self.group = env.get("NACOS_GROUP", req["group"])
        need(self.group == req["group"], "Nacos Group 不匹配")
        self.user, self.password = credential("NACOS", (env.get("NACOS_USERNAME"), env.get("NACOS_PASSWORD")))
        self.opener = build_opener(ProxyHandler({}), NoRedirect())
        self.login()

    def login(self):
        need(self.user and self.password, "Nacos 登录凭据缺失")
        req = Request(
            self.base + "auth/user/login",
            data=urlencode(dict(username=self.user, password=self.password)).encode(),
        )
        with self.opener.open(req, timeout=10) as result:
            token = json.load(result).get("accessToken")
        need(token, "Nacos 登录验证失败")
        self.token = token

    def api(self, method, path, params):
        endpoint = self.base + path
        for attempt in range(2):
            data = urlencode(params).encode()
            req = Request(
                endpoint + ("?" + data.decode() if method == "GET" else ""),
                data=None if method == "GET" else data,
                headers={"accessToken": self.token},
            )
            try:
                with self.opener.open(req, timeout=10) as response:
                    payload = json.load(response)
            except HTTPError as exc:
                if exc.code in (401, 403) and attempt == 0 and method == "GET":
                    self.login()
                    continue
                try:
                    payload = json.load(exc)
                except (ValueError, UnicodeError):
                    raise Invalid("Nacos 接口或权限错误") from None
                if method == "GET" and path == "admin/cs/config" and payload.get("code") == 20004:
                    return None
                error = Unavailable if exc.code in (401, 403, 404, 405, 501) else Invalid
                raise error("Nacos 维护接口拒绝请求 HTTP " + str(exc.code)) from None
            if method == "GET" and path == "admin/cs/config" and payload.get("code") == 20004:
                return None
            need(payload.get("code") == 0, "Nacos 业务返回失败")
            return payload["data"]
        raise Invalid("Nacos 登录已过期")

    def item(self, name):
        params = dict(namespaceId=self.namespace, groupName=self.group, dataId=name)
        row = self.api("GET", "admin/cs/config", params)
        if row is None:
            return None
        need(
            isinstance(row, dict)
            and isinstance(row.get("content"), str)
            and row.get("dataId") == name
            and row.get("groupName") == self.group
            and (row.get("namespaceId") or "public") == self.namespace,
            "Nacos 回读身份错误 " + name,
        )
        return {"content": row["content"], "type": row.get("type")}

    def summary(self, row):
        return None if row is None else dict(sha256=digest(row["content"].encode()), type=row["type"])

    def plan(self):
        # 明确 namespace 存在，避免把错误 namespace 当作空环境创建。
        namespaces = self.api("GET", "admin/core/namespace/list", {})
        need(
            any((n.get("namespace") or "public") == self.namespace for n in namespaces), "Nacos namespace 不存在"
        )
        steps = {}
        for name, info in sorted(self.req["items"].items()):
            old = self.summary(self.item(name))
            dest = dict(sha256=info["hash"], type="yaml")
            if old != dest:
                need(not info["unselected"], "共享配置影响未选服务 " + name)
                need(
                    info["previous"] is None or old == dict(sha256=info["previous"], type="yaml"),
                    "远端配置偏离已验证基线，请协调核对 " + name,
                )
                steps[name] = dict(before=old, after=dest)
        return dict(target=[self.base, self.namespace, self.group], steps=steps)

    def apply(self, approved):
        current = self.plan()
        need(current["target"] == approved["target"], "Nacos 目标发生变化")
        for name, diff in current["steps"].items():
            need(diff == approved["steps"].get(name), "Nacos 计划已变化 " + name)
        for name, diff in current["steps"].items():
            old = self.item(name)
            need(self.summary(old) == diff["before"], "Nacos 发布前现场已变化 " + name)
            path = Path("/cfg/nacos") / self.group / name
            content = path.read_bytes()
            need(digest(content) == diff["after"]["sha256"], "Nacos 候选摘要错误")
            backup = Path("/backup") / (
                key([self.req["plan"], self.base, self.namespace, self.group, name]) + ".json"
            )
            if not backup.exists():
                write(backup, dict(name=name, before=old, plan=self.req["plan"]))
            outcome = self.api(
                "POST",
                "admin/cs/config",
                dict(
                    namespaceId=self.namespace,
                    groupName=self.group,
                    dataId=name,
                    type="yaml",
                    content=content.decode(),
                ),
            )
            need(outcome is True and self.summary(self.item(name)) == diff["after"], "Nacos 发布后回读失败 " + name)
        return self.plan()
