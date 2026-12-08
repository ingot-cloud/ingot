"""Recover an interrupted transaction written by the legacy Unix tool."""
import argparse
import os
from pathlib import Path
import sys

from storage import GROUPS, ROOT, Store
from runtime_env import Problem, require


def main():
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    commands = parser.add_subparsers(dest="action", required=True)
    recover = commands.add_parser("recover", allow_abbrev=False)
    recover.add_argument("--env", required=True, choices=GROUPS)
    recover.add_argument("--root", type=Path, help="原环境目录的父目录")
    args = parser.parse_args()

    root = (args.root or Path(__file__).resolve().parent).resolve()
    if args.env != "dev":
        require(args.root and not root.is_relative_to(ROOT), "TEST/PROD 必须指定仓库外的原 --root")
    store = Store(root / args.env, args.env)
    with store.session() as recovered:
        if not recovered:
            print("当前环境没有待恢复的旧事务。")


if __name__ == "__main__":
    os.umask(0o077)
    try:
        main()
    except Problem as exc:
        sys.exit(str(exc))
    except KeyboardInterrupt:
        sys.exit("已取消，重新运行恢复命令继续")
    except OSError as exc:
        sys.exit(f"请检查文件路径和权限 {exc.filename or ''} ({type(exc).__name__})")
    except (ValueError, KeyError, TypeError, AttributeError) as exc:
        sys.exit(f"请核对旧事务记录格式 ({type(exc).__name__})")
