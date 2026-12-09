#!/usr/bin/env python3
"""同步006正式种子、手工重建文件和空库初装文件；--check只读检查生成漂移。"""

import argparse

from database_sources import ROOT, render_bundle, render_init, sources
from generate_bootstrap import build
from generate_capability_migration import build as build_migration
from generate_member_migration import build as build_member_migration
from schema_comments import build as build_comments
from generate_framework_databases import build as build_framework
from service_init import SEQUENCE, check as check_services


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--check', action='store_true', help='只读核对种子和完整初始化文件')
    args = parser.parse_args()
    build_framework(check=args.check)
    build(check=args.check)
    build_migration(check=args.check)
    build_member_migration(check=args.check)
    build_comments(check=args.check)
    expected = render_bundle()
    init = render_init()
    target = sources('bundle')[0]
    init_target = ROOT / 'databases/init/iam.sql'
    sequence = ROOT / 'databases/init/sequence.json'
    if args.check:
        if not target.is_file() or target.read_text() != expected:
            raise SystemExit('ingot_iam.sql differs; run python3 tools/iam/generate_database.py')
        if not init_target.is_file() or init_target.read_text() != init:
            raise SystemExit('databases/init/iam.sql differs; run python3 tools/iam/generate_database.py')
        if not sequence.is_file() or sequence.read_text() != SEQUENCE:
            raise SystemExit('databases/init/sequence.json differs; run python3 tools/iam/generate_database.py')
    else:
        init_target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(expected)
        init_target.write_text(init)
        sequence.write_text(SEQUENCE)
    check_services()
    print('IAM initialization bundle verified')


if __name__ == '__main__':
    main()
