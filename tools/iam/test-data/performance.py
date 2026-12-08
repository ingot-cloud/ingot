"""Build the P02 browser identity pool through the existing IAM fixture APIs."""

from __future__ import annotations

import hashlib
import json
import os
import re
import secrets
from base64 import urlsafe_b64encode
from dataclasses import dataclass
from http.cookiejar import CookieJar
from pathlib import Path
from tempfile import NamedTemporaryFile
from time import sleep, time
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode, urlsplit
from urllib.request import HTTPCookieProcessor, HTTPRedirectHandler, Request, build_opener

from build import (
    IamSession,
    _ensure_account,
    _ensure_member,
    _ensure_tenant,
    _login_fixture,
    _password,
    _read_secrets,
    _require,
    _write_secrets,
    secrets_path,
    username_of,
)
from client import TransportError, payload_data
from lib import ConfigError, inventory_path, prepare, write_inventory

TENANT_COUNT = 20
ACTIVE_PLATFORM = 20
ACTIVE_TENANT = 180
RESERVE_PLATFORM = 2
RESERVE_TENANT = 20
PASSWORD_COMMIT_GRACE_SECONDS = 10


class StayOnAuthOrigin(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class PerformanceSession(IamSession):
    """Private confidential client flow for provisioning IAM identities."""

    def login(self, domain: str, username: str, password: str, org: str | None = None) -> str:
        oauth = self.config.get("oauth") or {}
        redirect = oauth.get("redirectUri") or ""
        uri = urlsplit(redirect)
        if uri.scheme != "https" or not uri.hostname or uri.username or uri.password or uri.fragment:
            raise ConfigError("P02 需提供已登记的 HTTPS oauth.redirectUri")
        client = self._oauth_client()
        verifier = secrets.token_urlsafe(48)
        challenge = urlsafe_b64encode(hashlib.sha256(verifier.encode("ascii")).digest()).decode("ascii").rstrip("=")
        state = secrets.token_urlsafe(24)
        query = dict(client_id=client[0], redirect_uri=redirect, scope=oauth.get("scope") or "system",
                     response_type="code", pre_grant_type="password", domain=domain, state=state,
                     code_challenge=challenge, code_challenge_method="S256")
        opener = build_opener(HTTPCookieProcessor(CookieJar()), StayOnAuthOrigin())

        def auth_request(path: str, form: dict | None = None) -> dict:
            url = self.auth + path
            body = urlencode(form).encode() if form is not None else None
            headers = {"Content-Type": "application/x-www-form-urlencoded"} if body is not None else {}
            try:
                with opener.open(Request(url, data=body, headers=headers), timeout=30) as response:
                    document = json.load(response)
            except HTTPError as exc:
                raise TransportError(exc.code, url, "授权请求失败") from exc
            except (URLError, ValueError) as exc:
                raise TransportError(0, url, "授权响应不可用") from exc
            if not isinstance(document, dict) or document.get("code") != "S0200":
                raise ConfigError("授权请求未成功")
            return payload_data(document)

        auth_request("/oauth2/pre_authorize", query | dict(username=username, password=password, user_type="0"))
        if org:
            query["org"] = org
        authorization = auth_request("/oauth2/authorize?" + urlencode(query))
        code = authorization.get("code")
        if not isinstance(code, str) or not code or authorization.get("state") != state:
            raise ConfigError("授权码响应与本次请求不一致")
        response = self.transport.request(
            "POST", f"{self.auth}/oauth2/token", basic=client,
            form=dict(grant_type="authorization_code", code=code, redirect_uri=redirect, code_verifier=verifier),
        )
        token = payload_data(response).get("accessToken") or response.get("access_token")
        if not isinstance(token, str) or not token:
            raise ConfigError("换码未返回访问令牌")
        return token

@dataclass(frozen=True)
class Browser:
    identity: str
    entry: str
    active: bool
    organizations: tuple[str, ...]


def browser_matrix(prefix: str, organizations: tuple[str, ...]) -> list[Browser]:
    platform = [
        Browser(f"{prefix}-p{index:03}", "platform", index < ACTIVE_PLATFORM, ())
        for index in range(ACTIVE_PLATFORM + RESERVE_PLATFORM)
    ]
    tenants = [
        Browser(
            f"{prefix}-t{index:03}", "tenant", index < ACTIVE_TENANT,
            (organizations[index % TENANT_COUNT], organizations[(index + 1) % TENANT_COUNT]),
        )
        for index in range(ACTIVE_TENANT + RESERVE_TENANT)
    ]
    return platform + tenants


def verify_context(session, token: str, account_id: str, entry: str, tenant: str | None) -> None:
    payload = payload_data(session.iam("GET", "/v1/me/bootstrap", token, tenant=tenant))
    context = payload.get("context")
    if not isinstance(context, dict):
        raise ConfigError("引导接口缺少当前身份")
    actual_tenant = context.get("tenantId")
    if (str(context.get("accountId")) != account_id or context.get("domain") != entry.upper()
            or (str(actual_tenant) if actual_tenant is not None else None) != tenant
            or not context.get("memberId")):
        raise ConfigError("引导接口返回的账号或组织与夹具不一致")


def write_fixture(path: Path, browsers: list[dict]) -> None:
    temporary = None
    try:
        with NamedTemporaryFile(mode="w", encoding="utf-8", dir=path.parent, delete=False) as handle:
            temporary = Path(handle.name)
            json.dump({"browsers": browsers, "refreshes": []}, handle, ensure_ascii=False, indent=2)
            handle.write("\n")
        temporary.replace(path)
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)


def wait_for_password_commit(inventory: dict) -> None:
    observed = inventory.get("lastPasswordChangeAt")
    if isinstance(observed, (int, float)):
        # Give the independent Auth credential fence time to settle without failed logins.
        remaining = PASSWORD_COMMIT_GRACE_SECONDS - max(0, time() - observed)
        if remaining > 0:
            sleep(remaining)


def performance_build(config: dict, run_id: str) -> dict:
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_-]{0,47}", run_id):
        raise ConfigError("性能夹具运行标识须为 1 至 48 位字母、数字、短线或下划线")
    old_mask = os.umask(0o077)
    try:
        return _build(config, f"perf-{run_id}")
    finally:
        os.umask(old_mask)


def _build(config: dict, run_id: str) -> dict:
    fingerprint = hashlib.sha256(run_id.encode()).hexdigest()
    prefix = f"perf-{fingerprint[:10]}"
    phone_range = int(fingerprint[:12], 16) % 100_000
    organizations = tuple(f"{prefix}-org{index:02}" for index in range(TENANT_COUNT))
    owners = {org: f"{prefix}-owner{index:02}" for index, org in enumerate(organizations)}
    browsers = browser_matrix(prefix, organizations)
    inventory = prepare(config, run_id)
    inventory_file = inventory_path(config, run_id)
    objects = inventory["objects"]
    credentials_file = secrets_path(inventory_file)
    passwords = _read_secrets(credentials_file)

    def checkpoint() -> None:
        _write_secrets(credentials_file, passwords)
        write_inventory(inventory_file, inventory)

    def checkpoint_password() -> None:
        inventory["lastPasswordChangeAt"] = time()
        checkpoint()

    session = PerformanceSession(config, None, os.getenv)
    governor_name = str(config.get("bootstrapUsername") or "platform")
    governor_password = _password(os.getenv, config, "platform-governor", passwords)
    stage = "平台治理账号登录"
    try:
        governor = session.login("PLATFORM", governor_name, governor_password)
        stage = "批量建账号"
        identities = list(owners.values()) + [browser.identity for browser in browsers]
        for index, identity in enumerate(identities):
            phone = f"199{phone_range:05}{index:03}"
            _ensure_account(session, governor, objects, identity, passwords, checkpoint, phone=phone)

        stage = "建组织并初始化所有者"
        wait_for_password_commit(inventory)
        for org, owner in owners.items():
            _ensure_tenant(session, governor, objects, org, owner, org, checkpoint)
            tenant = _require(objects, f"tenant:{org}")["id"]
            _login_fixture(session, owner, passwords, checkpoint_password, domain="TENANT", tenant=tenant, relogin=False)
        wait_for_password_commit(inventory)
        tenant_tokens = {}
        for org, owner in owners.items():
            tenant = _require(objects, f"tenant:{org}")["id"]
            tenant_tokens[org] = session.login("TENANT", username_of(owner), passwords[owner], org=tenant)

        stage = "建立平台与租户成员关系"
        for browser in browsers:
            if browser.entry == "platform":
                _ensure_member(session, governor, objects, domain="platform", identity=browser.identity,
                               tenant_id=None, departments=[])
            for org in browser.organizations:
                tenant = _require(objects, f"tenant:{org}")["id"]
                _ensure_member(session, tenant_tokens[org], objects, domain=org, identity=browser.identity,
                               tenant_id=tenant, departments=[])
            checkpoint()

        stage = "完成测试身份首次改密"
        for browser in browsers:
            first_org = next(iter(browser.organizations), None)
            tenant = _require(objects, f"tenant:{first_org}")["id"] if first_org else None
            _login_fixture(session, browser.identity, passwords, checkpoint_password,
                           domain=browser.entry.upper(), tenant=tenant, relogin=False)
        wait_for_password_commit(inventory)

        stage = "核对测试身份的引导接口"
        output = []
        for browser in browsers:
            account_id = _require(objects, f"account:{browser.identity}")["id"]
            tenants = [_require(objects, f"tenant:{org}")["id"] for org in browser.organizations]
            for tenant in tenants or [None]:
                token = session.login(browser.entry.upper(), username_of(browser.identity),
                                      passwords[browser.identity], org=tenant)
                verify_context(session, token, account_id, browser.entry, tenant)
            output.append(dict(entry=browser.entry, accountId=account_id, username=username_of(browser.identity),
                               password=passwords[browser.identity], initiallyActive=browser.active, tenants=tenants))
    except (ConfigError, TransportError) as exc:
        cause = exc
        while cause is not None and not isinstance(cause, TransportError):
            cause = cause.__cause__
        status = f"（HTTP {cause.status}）" if cause and cause.status else ""
        raise ConfigError(f"P02 夹具在「{stage}」失败{status}，请核对本轮隔离环境及服务日志") from None

    path = inventory_file.with_suffix(".fixture.json")
    write_fixture(path, output)
    return dict(fixturePath=str(path), activePlatform=ACTIVE_PLATFORM, activeTenant=ACTIVE_TENANT,
                reservePlatform=RESERVE_PLATFORM, reserveTenant=RESERVE_TENANT,
                tenants=TENANT_COUNT, verifiedBootstrapContexts=sum(len(row["tenants"]) or 1 for row in output))
