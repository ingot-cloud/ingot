#!/usr/bin/env bash
# 交付包和仓库共用入口，允许从编排目录之外调用。
set -euo pipefail
script_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd -P)
exec python3 -B "$script_dir/swarm_deploy.py" "$@"
