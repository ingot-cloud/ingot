#!/usr/bin/env bash
set -eu
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd -P)
root=$(dirname "$here")
usage() {
    printf '%s\n' "Ingot 环境准备手册 $here/README.md" \
        'setup.sh --help  查看用法。无参数读取 services-env/env.gradle，准备并检查 DEV。' \
        'setup.sh setup --env ENV [--env-root DIR]  从 env.gradle 准备并检查' \
        'setup.sh secrets --env ENV [--env-root DIR] [--report]  终端向导，非交互环境只显示报告' \
        'setup.sh inventory --env ENV [--env-root DIR]  只读检查并输出脱敏 JSON 清单' \
        'setup.sh plan|rotate|revoke|status|resume|retire|restore|bootstrap|publish --env ENV' \
        'setup.sh init --env ENV [--env-root DIR]  按 initialize 分组初始化数据库、Nacos 或账本' \
        'setup.sh check --env ENV [--env-root DIR] [--config-dir GROUP] [--compose-env FILE]' \
        'setup.sh check --env ENV --process-env --service NAME --config-dir GROUP' \
        'ENV 为 dev、test 或 prod。TEST/PROD 位于环境根目录下的 test、prod 子目录，缺省为仓库同级的 ingot-env。' \
        '环境根目录可用 --env-root、INGOT_ENV_ROOT 或 local.gradle 的 ingotLocal.environmentRoot 指定。' \
        'Setup 只写本机文件。数据库、Nacos 和账本要单独运行 init，或在 NEW 中把 initialize.apply 设为 true。'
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
