"""h2 whole-body transport crypto for the IAM test client."""

from __future__ import annotations

import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import time
from base64 import b64decode, b64encode, urlsafe_b64decode, urlsafe_b64encode

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec, padding, rsa, utils
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

HEADER = b'{"alg":"ES256","typ":"ingot-keyset"}'
CONTENT_TYPE = "application/vnd.ingot.crypto"
SUITE = "RSA_AES256GCM"
SM_SUITE = "SM2_SM4GCM"
FORMATS = {SUITE: "SPKI_DER", SM_SUITE: "SM2_UNCOMPRESSED"}


def sm_crypto(operation, **fields):
    """Invoke the trusted local shared bundle only when the signed manifest selects SM2."""
    module = os.environ.get("INGOT_H2_CRYPTO_MODULE")
    if not module or not Path(module).is_absolute() or not Path(module).is_file():
        raise ValueError("missing INGOT_H2_CRYPTO_MODULE")
    data = {name: b64encode(value).decode() if isinstance(value, bytes) else value for name, value in fields.items()}
    try:
        result = subprocess.run(["node", str(Path(__file__).with_name("h2-sm.mjs"))],
                                input=json.dumps(dict(data, operation=operation)).encode(),
                                capture_output=True, timeout=15, check=True,
                                env={"PATH": os.environ["PATH"], "INGOT_H2_CRYPTO_MODULE": module})
    except (OSError, subprocess.SubprocessError):
        raise ValueError("h2 SM operation failed") from None
    return tuple(b64decode(value, validate=True) for value in json.loads(result.stdout))


def b64url(data: bytes) -> str:
    return urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def b64url_decode(value: str) -> bytes:
    if not value or any(ch not in "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_" for ch in value):
        raise ValueError("non-canonical base64url")
    raw = urlsafe_b64decode(value + "=" * (-len(value) % 4))
    if b64url(raw) != value:
        raise ValueError("non-canonical base64url")
    return raw


def _lp(value: bytes) -> bytes:
    if len(value) > 65535:
        raise ValueError("field too long")
    return len(value).to_bytes(2, "big") + value


def _ascii(value: str) -> bytes:
    raw = value.encode("ascii")
    if len(raw) != len(value):
        raise ValueError("field is not ASCII")
    return raw


def request_context(kid: str, wrapped: bytes, nonce: bytes, timestamp: str, method: str,
                    gateway_path: str, raw_query: str, bff_version: str) -> bytes:
    headers = b"".join((
        _lp(_ascii("content-type")), _lp(_ascii(CONTENT_TYPE)),
        _lp(_ascii("in-bff-context-version")), _lp(_ascii(bff_version)),
    ))
    return b"".join((
        bytes([0x02]),
        _lp(_ascii("h2")), _lp(_ascii(SUITE)), _lp(_ascii(kid)),
        _lp(wrapped), _lp(nonce), _lp(_ascii(timestamp)),
        _lp(_ascii(method)), _lp(_ascii(gateway_path)), _lp(_ascii(raw_query)),
        _lp(headers),
    ))


def _info(kid: str, nonce: bytes, direction: str) -> bytes:
    return b"".join((
        bytes([0x02]),
        _lp(_ascii("h2")), _lp(_ascii(SUITE)), _lp(_ascii(kid)),
        _lp(nonce), _lp(_ascii(direction)),
    ))


def derive(cek: bytes, kid: str, nonce: bytes, direction: str) -> bytes:
    return HKDF(algorithm=hashes.SHA256(), length=32, salt=bytes(32), info=_info(kid, nonce, direction)).derive(cek)


def seal(key: bytes, iv: bytes, aad: bytes, plaintext: bytes) -> bytes:
    return iv + AESGCM(key).encrypt(iv, plaintext, aad)


def open_wire(key: bytes, aad: bytes, wire: bytes) -> bytes:
    if len(wire) < 28:
        raise ValueError("ciphertext too short")
    return AESGCM(key).decrypt(wire[:12], wire[12:], aad)


def response_aad(request_context_bytes: bytes, status: int, kid: str, hint: str) -> bytes:
    digest = hashlib.sha256(request_context_bytes).digest()
    return b"".join((
        bytes([0x02]),
        _lp(digest), _lp(_ascii(str(status))), _lp(_ascii(kid)), _lp(_ascii(hint)),
    ))


def _verify_jws(compact: str, public_keys):
    header, body, tail = compact.split(".")
    if b64url_decode(header) != HEADER:
        raise ValueError("unexpected JWS header")
    signature = b64url_decode(tail)
    if len(signature) != 64:
        raise ValueError("unexpected signature length")
    der = utils.encode_dss_signature(
        int.from_bytes(signature[:32], "big"), int.from_bytes(signature[32:], "big"))
    signed = f"{header}.{body}".encode()
    payload = b64url_decode(body)
    for key in public_keys:
        try:
            key.verify(der, signed, ec.ECDSA(hashes.SHA256()))
            return payload, key.public_numbers()
        except Exception:
            continue
    raise ValueError("manifest signature rejected")


def sign_manifest(private_keys, kid: str, public_spki: bytes, suite=SUITE) -> str:
    """Test helper. Two distinct roots sign the same payload."""
    not_before = int(time.time()) - 60
    payload = json.dumps({
        "version": 1, "purpose": "transport-crypto", "audience": "shared", "generation": 1,
        "issuedAt": not_before, "notBefore": not_before, "expiresAt": not_before + 14 * 24 * 3600,
        "activeKid": kid,
        "keys": [{
            "kid": kid, "suite": suite, "keyFormat": FORMATS[suite],
            "publicKey": b64url(public_spki), "status": "active",
        }],
    }, separators=(",", ":")).encode()
    return "\n".join(_sign_jws(key, payload) for key in private_keys)


def _sign_jws(private_key, payload: bytes) -> str:
    header = b64url(HEADER)
    body = b64url(payload)
    der = private_key.sign(f"{header}.{body}".encode(), ec.ECDSA(hashes.SHA256()))
    r, s = utils.decode_dss_signature(der)
    return f"{header}.{body}.{b64url(r.to_bytes(32, 'big') + s.to_bytes(32, 'big'))}"


def load_roots(encoded: list[str]):
    keys = [serialization.load_der_public_key(b64decode(item, validate=True)) for item in encoded]
    if not all(isinstance(key, ec.EllipticCurvePublicKey) and isinstance(key.curve, ec.SECP256R1) for key in keys):
        raise ValueError("unexpected root curve")
    return keys


def active_key(manifest: str, roots: list[str]) -> tuple[str, object]:
    """验证单签清单或由两把不同可信根签名的同一份清单。"""
    lines = manifest.split("\n")
    if len(lines) not in (1, 2) or not all(lines):
        raise ValueError("manifest must be one or two JWS lines")
    keys = load_roots(roots)
    first, signer = _verify_jws(lines[0], keys)
    if len(lines) == 2:
        second, other = _verify_jws(lines[1], keys)
        if first != second or signer == other:
            raise ValueError("invalid dual signature")
    document = json.loads(first)
    now = int(time.time())
    if (not isinstance(document, dict) or document.get("version") != 1
            or document.get("purpose") != "transport-crypto" or document.get("audience") != "shared"):
        raise ValueError("unexpected manifest")
    issued, start, end, generation = (document.get(k) for k in ("issuedAt", "notBefore", "expiresAt", "generation"))
    if (any(type(n) is not int for n in (issued, start, end, generation)) or not 1 <= generation < 2**53
            or not 0 <= issued <= start <= now < end or end - start > 2592000):
        raise ValueError("invalid manifest time window or generation")
    active, items = document.get("activeKid"), document.get("keys")
    if not isinstance(items, list):
        raise ValueError("missing manifest keys")
    seen = set()
    chosen = None
    for item in items:
        kid = item.get("kid") if isinstance(item, dict) else None
        if (not isinstance(kid, str) or not re.fullmatch(r"[A-Za-z0-9._-]{1,64}", kid)
                or kid in seen or kid in ("k-2026-07", "k-2026-08")
                or item.get("suite") not in FORMATS or item.get("keyFormat") != FORMATS[item["suite"]]
                or item.get("status") != ("active" if kid == active else "accept")):
            raise ValueError("invalid manifest key")
        seen.add(kid)
        if kid == active:
            chosen = item
    if chosen is None:
        raise ValueError("missing active key")
    raw = b64url_decode(chosen.get("publicKey"))
    if chosen["suite"] == SM_SUITE:
        if len(raw) != 65 or raw[0] != 4:
            raise ValueError("invalid SM2 point")
        return active, raw
    public = serialization.load_der_public_key(raw)
    if not isinstance(public, rsa.RSAPublicKey) or public.key_size != 2048:
        raise ValueError("expected RSA 2048")
    return active, public


def wrap_cek(public_key, cek: bytes) -> bytes:
    return public_key.encrypt(cek, padding.OAEP(
        mgf=padding.MGF1(hashes.SHA256()), algorithm=hashes.SHA256(), label=None))
