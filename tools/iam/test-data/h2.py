"""h2 whole-body transport crypto for the IAM test client. RSA suite only."""

from __future__ import annotations

import hashlib
import json
import time
from base64 import b64decode, b64encode, urlsafe_b64decode, urlsafe_b64encode

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec, padding, utils
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

HEADER = b'{"alg":"ES256","typ":"ingot-keyset"}'
CONTENT_TYPE = "application/vnd.ingot.crypto"
SUITE = "RSA_AES256GCM"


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


def _verify_jws(compact: str, public_keys) -> bytes:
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
            return payload
        except Exception:
            continue
    raise ValueError("manifest signature rejected")


def sign_manifest(private_keys, kid: str, public_spki: bytes) -> str:
    """Test helper. Two distinct roots sign the same payload."""
    not_before = int(time.time()) - 60
    payload = json.dumps({
        "version": 1, "purpose": "transport-crypto", "audience": "shared", "generation": 1,
        "issuedAt": not_before, "notBefore": not_before, "expiresAt": not_before + 14 * 24 * 3600,
        "activeKid": kid,
        "keys": [{
            "kid": kid, "suite": SUITE, "keyFormat": "SPKI_DER",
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
    return [serialization.load_der_public_key(b64decode(item, validate=True)) for item in encoded]


def active_key(manifest: str, roots: list[str]) -> tuple[str, object]:
    """Return the active kid and an RSA public key. Both signatures must verify."""
    lines = manifest.split("\n")
    if len(lines) != 2 or not lines[0] or not lines[1]:
        raise ValueError("manifest must be two JWS lines")
    keys = load_roots(roots)
    first = _verify_jws(lines[0], keys)
    second = _verify_jws(lines[1], keys)
    if first != second:
        raise ValueError("dual-signed payloads differ")
    document = json.loads(first)
    now = int(time.time())
    if document.get("purpose") != "transport-crypto" or document.get("audience") != "shared":
        raise ValueError("unexpected manifest")
    if not (int(document["notBefore"]) <= now < int(document["expiresAt"])):
        raise ValueError("manifest is outside its validity window")
    active = document["activeKid"]
    chosen = next(item for item in document["keys"] if item["kid"] == active and item["status"] == "active")
    if chosen["suite"] != SUITE:
        raise ValueError("active suite is not RSA_AES256GCM")
    public = serialization.load_der_public_key(b64url_decode(chosen["publicKey"]))
    return active, public


def wrap_cek(public_key, cek: bytes) -> bytes:
    return public_key.encrypt(cek, padding.OAEP(
        mgf=padding.MGF1(hashes.SHA256()), algorithm=hashes.SHA256(), label=None))
