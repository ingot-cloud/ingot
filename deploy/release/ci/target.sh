#!/usr/bin/env bash
# 由目标机管理员与 receive.sh 独立安装。专用 SSH key 的 forced command 只传固定配置目录。
set -euo pipefail
umask 077
fail() { printf '%s\n' "$1" >&2; exit 1; }
[[ $# == 1 ]] || fail '需要目标清单目录'
config=$(realpath -e -- "$1")
IFS=$'\t' read -r target env instance root spool extra < "$config/target.tsv"
[[ "$target" =~ ^[a-zA-Z0-9][a-zA-Z0-9_.-]*$ && "$env" =~ ^(test|prod)$ && "$instance" =~ ^[a-z0-9][a-z0-9_-]{0,47}$ && -z "$extra" ]] || fail '目标清单无效'
[[ "$root" != / && "$root" == /* && "$(realpath -m -- "$root")" == "$root" ]] || fail '安装根无效'
[[ "$spool" != / && "$spool" == /* && "$(realpath -e -- "$spool")" == "$spool" && -d "$spool" && -O "$spool" && "$(stat -c %a -- "$spool")" == 700 ]] || fail '需要专用暂存目录'
request=${SSH_ORIGINAL_COMMAND:-}
if [[ "$request" == "ingot status $target $env" ]]; then
    if [[ -f "$root/deploy.sh" ]]; then exec bash "$root/deploy.sh" status; fi
    [[ ! -e "$root/current" && ! -e "$root/state/pending.json" ]] || fail '现场存在未结记录，请在目标机核对引导入口'
    printf '{"status":"success","result":{"verified":null,"operation":null}}\n'
    exit 0
fi
# 完整匹配线协议。所有传入字段都是标识，目录来自管理员清单。
pattern='^ingot (probe|receive|apply) ([A-Za-z0-9][A-Za-z0-9_.-]*) (test|prod) (install|upgrade) ([a-f0-9]{64}) ([A-Za-z0-9][A-Za-z0-9_.@-]{0,127}) ([A-Za-z0-9][A-Za-z0-9_.-]{0,127})$'
[[ "$request" =~ $pattern ]] || fail '未知 SSH 请求'
verb=${BASH_REMATCH[1]}; target_id=${BASH_REMATCH[2]}; environment=${BASH_REMATCH[3]}
op=${BASH_REMATCH[4]}; digest=${BASH_REMATCH[5]}; actor=${BASH_REMATCH[6]}; ticket=${BASH_REMATCH[7]}
[[ "$target" == "$target_id" && "$env" == "$environment" ]] || fail '目标不匹配'
approval="$config/approvals/$actor/$ticket.tsv"
[[ -f "$approval" && "$(realpath -e -- "$approval")" == "$approval" ]] || fail '缺少绑定此用户、操作及制品的审批'
IFS=$'\t' read -r auth_env auth_instance auth_root auth_op scope auth_sha baseline plan requester approver expires reference extra < "$approval"
id='^[A-Za-z0-9][A-Za-z0-9_.@-]{0,127}$'
[[ "$auth_env" == "$env" && "$auth_instance" == "$instance" && "$auth_root" == "$root" && "$auth_op" == "$op" && "$auth_sha" == "$digest" && "$requester" == "$actor" && -z "$extra" ]] || fail '审批目标或制品不匹配'
[[ "$scope" =~ ^(full|update-[a-z-]+)$ && "$baseline" =~ ^(none|deploy-[0-9a-f]{24})$ && "$plan" =~ ^(new|plan-[0-9a-f]{24})$ && "$expires" =~ ^[1-9][0-9]{0,10}$ && "$approver" =~ $id && "$reference" =~ $id ]] || fail '审批字段无效'
[[ "$expires" -gt "$(date +%s)" && ( "$env" != prod || "$requester" != "$approver" ) ]] || fail '审批过期或缺少 PROD 独立审批'
dir="$spool/$target/$digest"
mkdir -p -- "$dir"
[[ "$(realpath -e -- "$dir")" == "$dir" ]] || fail '暂存位置无效'
archive="$dir/package.tar.gz"
verified() { [[ -f "$archive" && ! -L "$archive" && "$(sha256sum < "$archive")" == "$digest  -" ]]; }
if [[ "$verb" == probe ]]; then
    if [[ -e "$archive" ]]; then verified || fail '已存归档损坏'; echo stored; else echo missing; fi
    exit 0
fi
scratch=$(mktemp -d "$dir/.ssh-XXXXXXXX")
trap 'rm -rf -- "$scratch"' EXIT
case "$verb" in
    receive)
        cat > "$scratch/upload"
        [[ "$(sha256sum < "$scratch/upload")" == "$digest  -" ]] || fail '传输后摘要不匹配'
        if ! ln -- "$scratch/upload" "$archive" 2>/dev/null; then verified || fail '暂存归档冲突'; fi
        echo stored;;
    apply)
        verified || fail '待部署归档缺失或损坏'
        kit=$(bash "$(dirname -- "$0")/receive.sh" "$archive" "$digest" "$scratch")
        IFS=$'\t' read -r packaged_env _ packaged_scope < "$kit/release.tsv"
        [[ "$env" == "$packaged_env" && "$scope" == "$packaged_scope" && ( "$op" != install || "$scope" == full ) ]] || fail '归档环境或安装范围不匹配'
        # 仅安装根允许空格等路径字符，其余 JSON 字段均已按上面标识规则核对。
        [[ ! "$root" =~ [[:cntrl:]] ]] || fail '安装根含控制字符'
        json_root=${root//\\/\\\\}; json_root=${json_root//\"/\\\"}
        printf '{"environment":"%s","instance":"%s","root":"%s","action":"%s","scope":"%s","sha256":"%s","current":"%s","plan":"%s","requester":"%s","approver":"%s","expiresUnix":%s,"reference":"%s"}\n' \
            "$env" "$instance" "$json_root" "$op" "$scope" "$digest" "$baseline" "$plan" "$actor" "$approver" "$expires" "$reference" >"$scratch/ci.json"
        receipts=()
        for field in evidence acceptance; do
            file="${approval%.tsv}.$field.json"
            if [[ -f "$file" ]]; then
                [[ "$(realpath -e -- "$file")" == "$file" ]] || fail '目标机回执路径无效'
                install -m 600 -- "$file" "$scratch/$field.json"
                receipts+=("--$field" "$scratch/$field.json")
            fi
        done
        # 绑定到现场的审批由部署工具在实例锁内复查。外部写入及业务回执留在目标机。
        bash "$kit/deploy.sh" "$op" --install-dir "$root" --archive "$archive" --sha256 "$digest" --ci-approval "$scratch/ci.json" "${receipts[@]}";;
esac
