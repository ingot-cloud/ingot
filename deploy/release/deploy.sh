#!/usr/bin/env bash
# 从独立渠道验证原归档摘要后解包，再运行此入口。
set -euo pipefail
umask 077
pkg=$(cd -P -- "$(dirname -- "$0")" && pwd)
op=${1:-check}
if (($#)); then shift; fi
inherited_root=
case "$op" in db|nacos|middleware|ledger)
    if [[ "${1:-}" == --installed-root && $# -ge 3 ]]; then inherited_root=$2; shift 2; fi
    [[ "${1:-}" == apply ]] || { echo '需要 apply 子命令' >&2; exit 2; }
    shift; op="$op-apply";;
esac
case "$op" in db-apply|nacos-apply|middleware-apply|ledger-apply|check|prepare-tools|install|upgrade|status|logs|start|stop|restart|rollback|cleanup) ;; *) echo "未知操作" >&2; exit 2;; esac
fail() { echo "$1" >&2; exit 1; }
dest=${INGOT_INSTALL_DIR:-}
archive= expected=${INGOT_PACKAGE_SHA256:-} credential= kind= input= plan= service= target= approval= installed=$inherited_root proof= acceptance= ci_approval=
bootstrap=
while (($#)); do
    if [[ "$1" == --bootstrap ]]; then
        [[ "$op" == install ]] || fail '--bootstrap 只用于首次 install'
        bootstrap=1
        shift
        continue
    fi
    (($# >= 2)) && [[ -n "$2" ]] || fail '缺少选项值'
    case "$1" in
        --install-dir) dest=$2;; --archive) archive=$2;; --sha256) expected=$2;;
        --config-dir) input=$2;; --identity|--passphrase-file) [[ -z "$credential" ]] || fail '凭据互斥'; credential=$2; kind=$1;;
        --service) service=$2;; --to) target=$2;; --plan) plan=$2;; --approval) approval=$2;;
        --ci-approval) ci_approval=$2;;
        --evidence) proof=$2;; --acceptance) acceptance=$2;; --installed-root) installed=$2;;
        *) fail '未知选项';;
    esac
    shift 2
done
if [[ -n "$ci_approval" ]]; then
    [[ "$op" == install || "$op" == upgrade ]] || fail 'CI 部署审批仅用于安装或升级'
fi
scratch=$(mktemp -d)
child=
finish() {
    if [[ -n "$child" ]]; then
        if [[ -s "$scratch/cid" ]]; then docker rm -f "$(cat "$scratch/cid")" >/dev/null 2>&1 || true; fi
        kill "$child" 2>/dev/null || true
        wait "$child" 2>/dev/null || true
    fi
    rm -rf -- "$scratch"
}
trap finish EXIT
trap 'exit 130' INT TERM HUP
if [[ "$op" == *-apply && -z "$installed" ]]; then
    IFS=$'\t' read -r new_env _ <"$pkg/release.tsv"
    [[ "$new_env" == test || "$new_env" == prod ]] || fail '环境无效'
    root=${dest:-/srv/ingot/$new_env}
    [[ -f "$root/deploy.sh" ]] || fail '请先运行 install 或 upgrade 建立待办计划'
    args=("${op%-apply}" apply --plan "$plan")
    [[ -z "$approval" ]] || args+=(--approval "$approval")
    exec bash "$root/deploy.sh" "${args[@]}"
fi
if [[ -n "$installed" ]]; then
    [[ "$installed" == /* && "$pkg" == "$installed"/artifacts/* && -z "$archive" ]] || fail '已安装入口定位冲突'
    [[ -z "$dest" || "$dest" == "$installed" ]] || fail '安装根冲突'
    dest=$installed
    expected=${pkg##*/}
    [[ "$expected" =~ ^[a-f0-9]{64}$ ]] || fail '无效的已安装来源'
elif [[ "$op" == install || "$op" == upgrade || -n "$archive" || -n "$expected" ]]; then
    archive=${archive:-"$pkg.tar.gz"}
    [[ -f "$archive" && "$expected" =~ ^[a-f0-9]{64}$ ]] || fail '请提供 --archive 与独立取得的 --sha256'
    cp --reflink=auto -- "$archive" "$scratch/package"
    archive="$scratch/package"
    [[ "$(sha256sum < "$archive")" == "$expected  -" ]] || fail '整包摘要不符'
    # 允许解包目录改名，原归档仅接受打包器的单个可移植根名。
    tar -tzf "$archive" >"$scratch/members"
    IFS=/ read -r stem _ <"$scratch/members"
    [[ "$stem" =~ ^ingot-[A-Za-z0-9_.-]+$ ]] || fail '归档根无效'
    tar -xzOf "$archive" "$stem/SHA256SUMS" | cmp -s - "$pkg/SHA256SUMS" || fail '解包目录不属于该归档'
    # 原件仍由交接方保留。校验完立即释放私有副本，避免在 tmpfs 上挤占启动服务所需内存。
    rm -- "$scratch/package"
elif [[ "$op" != check && "$op" != prepare-tools ]]; then
    fail '请使用安装根的稳定入口'
fi
cd "$pkg"
sha256sum --status -c SHA256SUMS || fail '包内文件校验失败'
[[ "$(uname -s)" == Linux ]] || fail '目标机需要 Linux'
case "$(uname -m)" in x86_64) platform=linux/amd64;; aarch64|arm64) platform=linux/arm64;; *) fail '未知目标平台';; esac
case "$(docker info --format '{{.OSType}}/{{.Architecture}}')" in
    linux/x86_64|linux/amd64) engine=linux/amd64;;
    linux/aarch64|linux/arm64) engine=linux/arm64;;
    *) fail 'Docker Engine 的系统或架构不受支持';;
esac
[[ "$platform" == "$engine" ]] || fail '主机与 Docker Engine 平台不一致'
iid=
while IFS=$'\t' read -r p id ref f sum; do
    [[ "$p" == "$platform" ]] || continue
    [[ "$id" =~ ^sha256:[a-f0-9]{64}$ && -z "$iid" ]] || fail '工具引导记录无效'
    iid=$id
    if ! docker image inspect "$id" >/dev/null 2>&1; then
        case "$op" in *-apply|check|status|logs) fail "工具镜像尚未准备，请执行 ./deploy.sh prepare-tools（$p）";; esac
        if [[ "$f" == - ]]; then
            [[ "$ref" =~ @sha256:[a-f0-9]{64}$ ]] || fail '在线工具摘要无效'
            docker pull --platform "$p" "$ref" >&2
            [[ "$(docker image inspect -f '{{.Id}}' "$ref")" == "$id" ]] || fail '仓库工具身份不符'
        else
            [[ "$f" == images/* && "$f" != *..* && "$(sha256sum < "$f")" == "$sum  -" ]] || fail '工具 TAR 校验失败'
            docker load -i "$f" >&2
        fi
    fi
done < tools.tsv
[[ -n "$iid" && "$(docker image inspect --format '{{.Id}} {{.Os}}/{{.Architecture}}' "$iid")" == "$iid $platform" ]] || fail '工具身份或平台不符'
tool=(docker run --rm --pull=never --network none --read-only --cap-drop ALL --security-opt no-new-privileges --user "$(id -u):$(id -g)")
"${tool[@]}" -v "$pkg:/release:ro" "$iid" /release
if [[ "$op" == prepare-tools ]]; then echo '制品与工具引导记录核验通过。'; exit 0; fi
IFS=$'\t' read -r env mode scope < release.tsv
[[ "$env" == test || "$env" == prod ]] || fail '未知环境'
[[ "$mode" == external || "$mode" == PUBLIC_KEY || "$mode" == PASSPHRASE ]] || fail '未知配置保护方式'
if [[ "$scope" == components ]]; then
    [[ "$op" != install ]] || fail '首次安装需要对应审计模式的全量包'
    [[ -z "$input" && -z "$credential" ]] || fail '只含组件的更新沿用已验证配置，不接受配置或解密参数'
fi
dest=${dest:-/srv/ingot/$env}
[[ "$dest" == /* && "$dest" != / && "$dest" != *:* && "$dest" != *,* && "$dest" != *$'\n'* ]] || fail '安装根须为独立绝对路径'
[[ "$(realpath -m -- "$dest")" == "$dest" ]] || fail '安装根包含链接或非标准路径'
if [[ -z "$installed" ]]; then
    [[ "$pkg/" != "$dest/"* && "$dest/" != "$pkg/"* ]] || fail '安装根与解压目录重叠'
fi
source "$pkg/services/host-operations.sh"
source "$pkg/services/maintenance-host.sh"
run_instance
