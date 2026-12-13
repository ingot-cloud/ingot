"""将经独立核对的公开交付策略转换为临时前端检出的 trust.ts。"""
import argparse
import base64
import hashlib
import json
from pathlib import Path
import sys


def render(policy):
    env = policy["environment"]
    minimum = policy["minimumGeneration"]
    roots = policy["roots"]
    if (set(policy) != {"environment", "minimumGeneration", "roots"} or env not in ("test", "prod")
            or type(minimum) is not int or not 1 <= minimum < 2**53
            or not isinstance(roots, list) or not 1 <= len(roots) <= 2 or len(set(roots)) != len(roots)):
        raise ValueError()
    fields = ["ingot-h2-v1", env, str(minimum)]
    for value in roots:
        der = base64.b64decode(value, validate=True)
        if (len(der) != 91 or base64.b64encode(der).decode() != value
                or not value.startswith("MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE")):
            raise ValueError()
        fields.append(base64.urlsafe_b64encode(der).decode().rstrip("="))
        print("SPKI SHA-256", hashlib.sha256(der).hexdigest(), file=sys.stderr)
    # 把环境、世代和实际消费的根放在同一字符串，打包时可逐字核对，不依赖变量名。
    return f'''const [, , minimum, ...roots] = "{":".join(fields)}".split(":");
export const MIN_GENERATION = Number(minimum);
export const BUILTIN_ROOT_SPKIS = roots;
'''


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("policy", type=Path)
    args = parser.parse_args()
    try:
        print(render(json.loads(args.policy.read_text(encoding="utf-8"))), end="")
    except (KeyError, TypeError, ValueError, OSError):
        sys.exit("请提供目标环境、最低世代及 1 至 2 把标准 Base64 P-256 SPKI 公钥")
