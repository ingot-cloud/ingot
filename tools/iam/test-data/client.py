"""stdlib HTTP 客户端。不把 Authorization、密码写入报告。"""

from __future__ import annotations

import json
import re
import secrets
from base64 import b64decode, b64encode
from time import time_ns
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode, urlparse
from urllib.request import Request, urlopen


class TransportError(RuntimeError):
    """远端 HTTP 调用失败。"""

    def __init__(self, status: int, url: str, body: str):
        self.status = status
        self.url = url
        self.body = body
        super().__init__(f"HTTP {status} {urlparse(url).path}: {body[:300]}")


_ENCRYPTED = re.compile(
    r"^POST /(?:iam/v1/(?:platform/accounts(?:/[^/]+/reset-password)?|platform/applications/[^/]+/purge"
    r"|tenant/members|tenant/settings/owner-transfer)|bff/auth/(?:platform|tenant)/login)$"
    r"|^GET /member/v1/app/user$|^PUT /iam/v1/me/password$"
)


class HttpTransport:
    """基于 urllib 的 JSON/表单传输。标记过的接口走 h2 整包加密。"""

    def __init__(self, gateway: str, trusted_roots: list[str] | None = None):
        self.gateway = gateway
        self.key_url = f"{gateway}/crypto/public-keys"
        self.trusted_roots = list(trusted_roots or [])

    def request(
        self,
        method: str,
        url: str,
        *,
        headers: dict | None = None,
        json_body: dict | None = None,
        form: dict | None = None,
        basic: tuple[str, str] | None = None,
        timeout: int = 30,
    ) -> dict:
        path = urlparse(url.removeprefix(self.gateway)).path
        if _ENCRYPTED.fullmatch(f"{method.upper()} {path}"):
            parsed = self._hybrid(method, url, headers, json_body, timeout)
        else:
            parsed = self._send(method, url, headers, json_body, form, basic, timeout)
        if not isinstance(parsed, dict):
            raise TransportError(0, url, "响应不是 JSON 对象")
        return parsed

    def _hybrid(self, method, url, headers, json_body, timeout):
        try:
            from cryptography.exceptions import InvalidTag
            import h2
        except ImportError as exc:
            raise TransportError(0, url, "IAM 凭证接口需要 Python cryptography 依赖") from exc
        if not self.trusted_roots:
            raise TransportError(0, self.key_url, "缺少验清单用的根公钥")
        status, response_headers, raw = self._exchange("GET", self.key_url, None, None, timeout)
        if status != 200:
            raise TransportError(status, self.key_url, raw.decode(errors="replace")[:300])
        try:
            kid, public_key = h2.active_key(raw.decode(), self.trusted_roots)
            sm = isinstance(public_key, bytes)
            cek = secrets.token_bytes(16 if sm else 32)
            nonce = secrets.token_bytes(16)
            timestamp = str(time_ns() // 1_000_000)
            parsed = urlparse(url.removeprefix(self.gateway))
            version = ""
            for name, value in (headers or {}).items():
                if name.lower() == "in-bff-context-version":
                    version = value
            plaintext = b"" if json_body is None else json.dumps(json_body).encode()
            if method.upper() == "GET" and plaintext:
                raise TransportError(0, url, "加密 GET 不接受业务正文")
            if sm:
                binding = dict(timestamp=timestamp, method=method.upper(), gatewayPath=parsed.path,
                               rawQuery=parsed.query, bffContextVersion=version)
                wrapped, context, wire = h2.sm_crypto("seal", kid=kid, point=public_key, cek=cek, nonce=nonce,
                                                      iv=secrets.token_bytes(12), binding=binding, plaintext=plaintext)
            else:
                wrapped = h2.wrap_cek(public_key, cek)
                context = h2.request_context(
                    kid, wrapped, nonce, timestamp, method.upper(), parsed.path, parsed.query, version)
                wire = h2.seal(h2.derive(cek, kid, nonce, "req"), secrets.token_bytes(12), context, plaintext)
        except (ValueError, TypeError) as exc:
            raise TransportError(0, self.key_url, "公钥清单不可用") from exc
        crypto_headers = dict(headers or {}) | {
            "Content-Type": h2.CONTENT_TYPE,
            "In-Crypto-Md": "h2", "In-Crypto-Kv": kid, "In-Crypto-Sk": h2.b64url(wrapped),
            "In-Crypto-No": h2.b64url(nonce), "In-Crypto-Ts": timestamp,
        }
        if method.upper() == "GET":
            crypto_headers["In-Crypto-Tag"] = h2.b64url(wire)
            wire = None
        status, response_headers, raw = self._exchange(method, url, crypto_headers, wire, timeout)
        response = {name.lower(): value for name, value in response_headers.items()}
        content_type = response.get("content-type", "").split(";", 1)[0].strip().lower()
        if (content_type != h2.CONTENT_TYPE or response.get("in-crypto-md") != "h2"
                or response.get("in-crypto-kv") != kid or "in-crypto-al" in response or "in-crypto-en" in response):
            raise TransportError(status, url, "h2 响应未经认证，操作结果未知")
        hint = response.get("in-crypto-nh", "")
        try:
            if sm:
                opened, = h2.sm_crypto("open", kid=kid, cek=cek, nonce=nonce, context=context,
                                       status=status, hint=hint, wire=raw)
            else:
                opened = h2.open_wire(h2.derive(cek, kid, nonce, "resp"),
                                      h2.response_aad(context, status, kid, hint), raw)
            decoded = json.loads(opened) if opened else {}
        except (InvalidTag, ValueError, json.JSONDecodeError) as exc:
            raise TransportError(status, url, "h2 响应解密或解析失败") from exc
        if not isinstance(decoded, dict):
            raise TransportError(status, url, "h2 明文不是 JSON 对象")
        return decoded

    def _exchange(self, method, url, headers, body, timeout):
        request = Request(url, data=body, headers=dict(headers or {}), method=method)
        try:
            with urlopen(request, timeout=timeout) as response:
                return response.status, {key.lower(): value for key, value in response.headers.items()}, response.read()
        except HTTPError as exc:
            raw = exc.read() if exc.fp else b""
            return exc.code, {key.lower(): value for key, value in exc.headers.items()}, raw
        except URLError as exc:
            raise TransportError(0, url, str(exc.reason)) from exc

    def _send(self, method, url, headers, json_body, form, basic, timeout):
        payload = None
        request_headers = dict(headers or {})
        if form is not None:
            payload = urlencode(form).encode()
            request_headers["Content-Type"] = "application/x-www-form-urlencoded"
        elif json_body is not None:
            payload = json.dumps(json_body).encode()
            request_headers["Content-Type"] = "application/json"
        if basic:
            token = b64encode(f"{basic[0]}:{basic[1]}".encode()).decode()
            request_headers["Authorization"] = f"Basic {token}"
        request = Request(url, data=payload, headers=request_headers, method=method)
        try:
            with urlopen(request, timeout=timeout) as response:
                raw = response.read().decode()
        except HTTPError as exc:
            raw = exc.read().decode() if exc.fp else ""
            raise TransportError(exc.code, url, raw) from exc
        except URLError as exc:
            raise TransportError(0, url, str(exc.reason)) from exc
        if not raw:
            return {}
        try:
            parsed = json.loads(raw)
        except json.JSONDecodeError as exc:
            raise TransportError(0, url, raw) from exc
        return parsed


def payload_data(body: dict) -> dict:
    data = body.get("data")
    return data if isinstance(data, dict) else {}


def resource_version(data: dict) -> str:
    version = data.get("version")
    if version is None or version == "":
        return "0"
    return str(version)


def created_resource(body: dict) -> dict:
    data = payload_data(body)
    resource_id = data.get("id")
    if not resource_id:
        raise TransportError(0, "", "响应缺少 data.id")
    return {
        "id": str(resource_id),
        "version": resource_version(data),
    }


def resource_identity(body: dict) -> dict | None:
    data = payload_data(body)
    record = data.get("record") if isinstance(data.get("record"), dict) else data
    if not isinstance(record, dict) or not record.get("id"):
        return None
    return {
        "id": str(record["id"]),
        "username": record.get("username"),
        "version": resource_version(data if data.get("version") is not None else record),
    }


def page_records(body: dict) -> list:
    data = payload_data(body)
    items = data.get("items") or data.get("records") or []
    if not isinstance(items, list):
        return []
    records = []
    for item in items:
        if isinstance(item, dict) and isinstance(item.get("record"), dict):
            records.append(item["record"])
        elif isinstance(item, dict):
            records.append(item)
    return records
