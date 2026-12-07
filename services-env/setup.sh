#!/usr/bin/env bash
set -eu
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd -P)
root=$(dirname "$here")
usage() {
    printf '%s\n' "Ingot 环境准备手册 $here/README.md" \
        'setup.sh --help  查看用法。无参数读取 services-env/env.gradle，准备并检查 DEV。' \
        'setup.sh setup --env ENV [--env-dir DIR]  从 env.gradle 准备并检查' \
        'setup.sh init --env ENV [--env-dir DIR]' \
        'setup.sh import --env ENV --from-dir DIR --config-dir GROUP [--dry-run] [--env-dir DIR]' \
        'setup.sh prepare --env ENV [--config-dir GROUP] [--env-dir DIR]' \
        'setup.sh check --env ENV [--env-dir DIR] [--config-dir GROUP] [--compose-env FILE]' \
        'setup.sh check --env ENV --process-env --service NAME --config-dir GROUP' \
        'ENV 为 dev、test 或 prod。TEST/PROD 使用仓库外的直接目录，可用 --env-dir、专用环境变量或 local.gradle 指定。工具不发布、不操作数据库。'
}
case "${1:-}" in -h|--help) usage; exit 0;; esac
case "${2:-}" in -h|--help) usage; exit 0;; esac
java=${JAVA_HOME:+$JAVA_HOME/bin/}java
if ! command -v "$java" >/dev/null 2>&1 || ! "$java" --version >/dev/null 2>&1; then
    echo '请安装 JDK 21 并核对 JAVA_HOME 或 PATH。' >&2
    exit 2
fi
if [[ -e "$root/.git" ]] && ! command -v git >/dev/null 2>&1; then
    echo '请安装 Git 并核对 PATH。' >&2
    exit 2
fi
tools="$root/ingot-plugin/ingot-environment-plugin"
# 只让 Gradle 构建工具。环境文件和参数由前台 JVM 处理。
"$root/gradlew" -q --no-configuration-cache -p "$tools" :cli:installDist </dev/null
exec "$java" -cp "$tools/cli/build/install/cli/lib/*" com.ingot.env.Main "$root" "$@"
