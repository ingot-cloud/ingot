#!/usr/bin/env bash
# 交付包和仓库共用入口，允许从编排目录之外调用。
set -euo pipefail
script_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd -P)
# 未选择加密交付时保持原有外置运行文件入口。
for option in "$@"; do
    case "$option" in
        --release-dir|--state-dir|--identity|--passphrase-file|--release-dir=*|--state-dir=*|--identity=*|--passphrase-file=*|rollback)
            exec python3 -B "$script_dir/direct_delivery.py" swarm "$@" ;;
    esac
done
exec python3 -B "$script_dir/swarm_deploy.py" "$@"
