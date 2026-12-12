#!/usr/bin/env python3
"""在私有临时目录验证 age 双向互操作。依赖官方 age、age-keygen 和 pexpect。"""
import argparse
import os
from pathlib import Path
import secrets
import subprocess
import tempfile

import pexpect


def run(args, data=b"", ok=True):
    result = subprocess.run(list(map(str, args)), input=data, capture_output=True)
    assert (result.returncode == 0) == ok, (Path(args[0]).name, args[1], result.returncode)
    return result.stdout


def prompt(program, args, password, prompts):
    child = pexpect.spawn(str(program), list(map(str, args)), echo=False, timeout=45, encoding="utf-8")
    try:
        for pattern in prompts:
            child.expect(pattern)
            child.sendline(password)
        child.expect(pexpect.EOF)
        child.close()
        assert child.exitstatus == 0
    finally:
        child.close(force=True)


def verify(helper, age, keygen, directory):
    key = directory / "identity"
    pub = directory / "recipient"
    passfile = directory / "delivery.pass"
    sealed = directory / "message.age"
    plain = directory / "test-message"
    restored = directory / "restored"
    # age 1.4 默认生成混合密钥，交付协议只接受 X25519。旧版不支持 -pq。
    help_text = subprocess.run([keygen, "--help"], stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                               check=True).stdout
    generate = [keygen, "-pq=false"] if b"-pq" in help_text else [keygen]
    run([*generate, "-o", key])
    pub.write_bytes(run([keygen, "-y", key]))
    password = "合成口令 " + secrets.token_urlsafe(32) + " "
    passfile.write_text(password + "\r\n")
    passfile.chmod(0o600)
    plain.write_bytes(secrets.token_bytes(4096))
    for mode, credential, identity in [("PUBLIC_KEY", pub, key), ("PASSPHRASE", passfile, passfile)]:
        ciphertext = run([helper, "encrypt", mode, credential], plain.read_bytes())
        assert ciphertext.startswith(b"age-encryption.org/v1\n")
        sealed.write_bytes(ciphertext)
        if mode == "PUBLIC_KEY":
            assert run([age, "-d", "-i", key, sealed]) == plain.read_bytes()
            encoded = run([age, "-R", pub, plain])
        else:
            prompt(age, ["-d", "-o", restored, sealed], password, ["(?i)passphrase:"])
            assert restored.read_bytes() == plain.read_bytes()
            sealed.unlink()
            prompt(age, ["-p", "-o", sealed, plain], password, ["(?i)passphrase.*:", "(?i)passphrase.*:"])
            encoded = sealed.read_bytes()
        assert run([helper, "decrypt", mode, identity], encoded) == plain.read_bytes()
        run([helper, "decrypt", mode, identity], encoded[:-1], ok=False)
        wrong = directory / ("different-" + mode)
        if mode == "PUBLIC_KEY":
            run([*generate, "-o", wrong])
        else:
            wrong.write_text(secrets.token_urlsafe(40))
            wrong.chmod(0o600)
        run([helper, "decrypt", mode, wrong], encoded, ok=False)
    for value in (b"", b" \n", b"first\nsecond", b"extra\r", b"\xef\xbb\xbfpass"):
        passfile.write_bytes(value)
        run([helper, "check", "PASSPHRASE", passfile], ok=False)
    if os.name == "posix":
        passfile.write_text(password)
        passfile.chmod(0o644)
        run([helper, "check", "PASSPHRASE", passfile], ok=False)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    for name in ("helper", "age", "keygen"):
        parser.add_argument(name, type=Path)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory() as work:
        verify(args.helper, args.age, args.keygen, Path(work))
    print("PASS X25519 / scrypt 双向互操作、密文损坏及凭据格式和权限")
