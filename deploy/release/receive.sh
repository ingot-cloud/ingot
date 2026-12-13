#!/usr/bin/env bash
# 从受信渠道单独取得此脚本。GNU tar / coreutils，Linux Bash。
set -euo pipefail
umask 077
[[ $# == 3 && $2 =~ ^[a-f0-9]{64}$ ]] || { echo '用法：receive.sh <归档> <可信SHA-256> <已有目标父目录>' >&2; exit 2; }
parent=$(cd -P -- "$3" && pwd)
tmp=$(mktemp -d "$parent/.receive-XXXXXXXX")
trap 'rm -rf -- "$tmp"' EXIT
cp -- "$1" "$tmp/package"
[[ "$(sha256sum < "$tmp/package")" == "$2  -" ]] || { echo '来源摘要不符' >&2; exit 1; }
LC_ALL=C.UTF-8 tar --list --verbose --gzip --numeric-owner --full-time --quoting-style=escape --file "$tmp/package" >"$tmp/list"
declare -A seen
stem=
while read -r mode owner size date time name; do
    [[ ${mode:0:1} == - && "$name" == */* && "$name" != /* && "$name" != *\\* && "$name" != *//* && "/$name/" != */../* && "/$name/" != */./* ]] || { echo '归档路径或类型无效' >&2; exit 1; }
    root=${name%%/*}
    [[ "$root" =~ ^ingot-[a-zA-Z0-9._-]+$ && ( -z "$stem" || "$stem" == "$root" ) ]] || exit 1
    stem=$root
    lower=${name,,}; [[ ! ${seen["$lower"]+present} ]] || exit 1
    seen["$lower"]=1
done <"$tmp/list"
[[ -n "$stem" && ! -e "$parent/$stem" && ! -L "$parent/$stem" ]]
mkdir "$tmp/tree"
tar --extract --gzip --no-same-owner --no-same-permissions --keep-old-files --directory "$tmp/tree" --file "$tmp/package"
(
    cd "$tmp/tree/$stem"
    declare -A checks
    pattern='^([0-9a-f]{64})  (.+)$'
    while IFS= read -r line; do
        [[ "$line" =~ $pattern ]] || exit 1
        name=${BASH_REMATCH[2]}
        [[ "$name" != SHA256SUMS && ${seen["${stem,,}/${name,,}"]+listed} && -f "$name" && ! ${checks["$name"]+duplicate} ]] || exit 1
        checks["$name"]=1
    done <SHA256SUMS
    (( ${#seen[@]} == ${#checks[@]} + 1 ))
    sha256sum --status -c SHA256SUMS
    # MySQL 以容器内的 mysql 用户读取两个单文件只读挂载。仅恢复这两个已验公开文件的权限。
    # 上层目录仍为 0700，其他文件沿用接收时的私有权限。
    if [[ -f middleware/mysql/01-accounts.sh ]]; then chmod 0755 middleware/mysql/01-accounts.sh; fi
    if [[ -f middleware/mysql/nacos-schema.sql ]]; then chmod 0644 middleware/mysql/nacos-schema.sql; fi
)
mv -Tn -- "$tmp/tree/$stem" "$parent/$stem"
[[ ! -e "$tmp/tree/$stem" ]]
printf '%s\n' "$parent/$stem"
