"""Nacos 3 管理 API。写入仅在已授权的独占窗口复查原值后进行。"""
import json
import os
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
        try:
            self.login()
        except HTTPError as exc:
            # 仅在本记录刚启动的随包实例，用显式配置的管理员凭据调用一次性初始设置。
            if not (exc.code in (401, 403) and req.get("bootstrap") and req.get("newBundledNacos")
                    and self.base == "http://nacos:8848/nacos/v3/" and os.environ.get("NACOS_USERNAME") == "nacos"):
                raise
            setup = Request(self.base + "auth/user/admin", data=urlencode(dict(password=self.password)).encode())
            with self.opener.open(setup, timeout=10) as result:
                need(json.load(result).get("code") == 0, "Nacos 首次管理员初始化失败")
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

    def namespace_exists(self):
        namespaces = self.api("GET", "admin/core/namespace/list", {})
        need(isinstance(namespaces, list), "Nacos namespace 列表无效")
        return any((n.get("namespace") or "public") == self.namespace for n in namespaces)

    def plan(self):
        missing = not self.namespace_exists()
        need(not missing or (self.req.get("bootstrap") and self.namespace and self.namespace != "public"),
             "Nacos namespace 不存在")
        steps = {}
        for name, info in sorted(self.req["items"].items()):
            old = None if missing else self.summary(self.item(name))
            dest = dict(sha256=info["hash"], type="yaml")
            if old != dest:
                need(not info["unselected"], "共享配置影响未选服务 " + name)
                need(
                    info["previous"] is None or old == dict(sha256=info["previous"], type="yaml"),
                    "远端配置偏离已验证基线，请协调核对 " + name,
                )
                steps[name] = dict(before=old, after=dest)
        return dict(target=[self.base, self.namespace, self.group], steps=steps, createNamespace=missing)

    def apply(self, approved):
        current = self.plan()
        need(current["target"] == approved["target"], "Nacos 目标发生变化")
        if current["createNamespace"]:
            need(approved.get("createNamespace") and self.req.get("authorization") == "bootstrap",
                 "Nacos namespace 已变化")
            created = self.api("POST", "admin/core/namespace",
                               dict(namespaceId=self.namespace, namespaceName=self.namespace, namespaceDesc="ingot"))
            need(created is True and self.namespace_exists(), "Nacos namespace 创建后核验失败")
            current = self.plan()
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
