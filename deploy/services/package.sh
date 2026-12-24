#!/usr/bin/env bash
# 只交付编排与工具。实际运行文件和编排输入由部署方另行分发。
set -euo pipefail
if [[ $# != 1 || $1 == --help || $1 == -h ]]; then
    echo '用法: ./package.sh /path/to/new-services.tar.gz'
    [[ $# == 1 ]]
    exit
fi
archive=$1
[[ $archive == /* ]] || archive="$PWD/$archive"
cd "$(dirname "$0")"
files=(README.md SAME-ORIGIN-LOGIN.md FILE-CENTER.md services-env/README.md
       docker-compose.yml docker-compose.standalone.yml audit/docker-compose.standalone.yml
       env-templates/env.{4c8g,8c16g,16c32g}.template
       ingot-net.sh ingot-overlay.sh standalone-deploy.sh swarm-deploy.sh
       run-{auth,bff,gateway,iam,member,security,file}.sh
       runtime_env.py file_pool.py file_topology.py file-topology.example.json direct_delivery.py direct_material.py swarm_deploy.py swarm_capacity.py preflight.py)
for file in "${files[@]}"; do
    if [[ ! -f $file || -L $file || -L ${file%/*} ]]; then
        echo "请核对交付文件 $file" >&2
        exit 1
    fi
done
umask 077
temp=$(mktemp "${archive}.XXXXXX")
trap 'unlink "$temp"' EXIT
COPYFILE_DISABLE=1 tar -czf "$temp" "${files[@]}"
[[ ! -e $archive && ! -L $archive ]] || { echo '目标已存在，请指定新文件' >&2; exit 1; }
ln "$temp" "$archive"
echo "部署包已生成 $archive"
