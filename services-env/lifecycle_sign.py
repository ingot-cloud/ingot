"""在各签名人独立的私有目录生成 Ed25519 身份，或签署已复核的无秘密 JSON 文件。"""
import json
import os
from pathlib import Path
import sys

from cryptography.hazmat.primitives.serialization import Encoding, NoEncryption, PrivateFormat

from lifecycle import Ed25519PrivateKey, atomic, identifier, private, public, require, signed


def main():
    key_path = Path(os.environ["INGOT_SIGNING_KEY"])
    if sys.argv[1:] == ["generate"]:
        key = Ed25519PrivateKey.generate()
        with os.fdopen(os.open(key_path, os.O_CREAT | os.O_WRONLY | os.O_EXCL, 0o600), "wb") as stream:
            stream.write(key.private_bytes(Encoding.Raw, PrivateFormat.Raw, NoEncryption()))
            stream.flush()
            os.fsync(stream.fileno())
        print(public(key))
        return
    actor, source, output = sys.argv[1:]
    key = Ed25519PrivateKey.from_private_bytes(private(key_path))
    body = json.loads(private(Path(source)))
    require("actor" in body and not Path(output).exists())
    envelope = {"actor": identifier(actor), "signed": signed(key, body)}
    if actor != body["actor"] and body.get("checks") == ["isolated"]:
        envelope.update(actor=body["actor"], witness=actor)
    atomic(Path(output), envelope)


if __name__ == "__main__":
    try:
        main()
    except Exception:
        sys.exit("签名未完成，请核对身份文件、输入及输出路径。")
