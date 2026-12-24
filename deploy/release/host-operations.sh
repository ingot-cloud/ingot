# 经整包及文件清单核验，由 deploy.sh 加载。主机独占 Docker 调用，工具容器只处理已挂载的材料。
private_file() {
    [[ -f "$1" && ! -L "$1" && "$(realpath -- "$1")" == "$1" && -O "$1" ]] || fail '需要当前账户拥有的独立文件'
    (( (8#$(stat -c %a -- "$1") & 077) == 0 )) || fail '私有文件权限过宽'
}
private_dir() {
    [[ -d "$1" && -O "$1" && ! -L "$1" && "$(stat -c %a -- "$1")" == 700 ]] || fail '实例目录须属于当前用户且权限为 0700'
}
host_path() { if [[ "$1" == /* ]]; then printf '%s' "$1"; else printf '%s' "$dest/$1"; fi; }
load_settings() {
    instance=ingot-$env
    declare -gA settings=()
    configured= identity= passfile= timeout=300 interval=5 count=2 retain=3
    if [[ -e "$dest/deploy.env" || -L "$dest/deploy.env" ]]; then
        private_file "$dest/deploy.env"
        local line k v seen=' '
        while IFS= read -r line || [[ -n "$line" ]]; do
            line=${line%$'\r'}
            [[ -z "$line" || "$line" == \#* ]] && continue
            [[ "$line" =~ ^([A-Z][A-Z0-9_]*)=(.*)$ ]] || fail 'deploy.env 需要 KEY=value'
            k=${BASH_REMATCH[1]}; v=${BASH_REMATCH[2]}
            [[ "$seen" != *" $k "* && -n "$v" ]] || fail 'deploy.env 重复键或空值'
            seen+="$k "
            case "$k" in
                INSTANCE_NAME) instance=$v;; IDENTITY_FILE) identity=$v;; PASSPHRASE_FILE) passfile=$v;;
                CONFIG_INPUT_DIR) configured=$v;; HEALTH_TIMEOUT_SECONDS) timeout=$v;; HEALTH_INTERVAL_SECONDS) interval=$v;;
                HEALTH_SUCCESS_COUNT) count=$v;; RETAIN_PREVIOUS_RELEASES) retain=$v;;
                DB_*_ADMIN_USERNAME|DB_*_ADMIN_PASSWORD_FILE|DB_ADMIN_USERNAME|DB_ADMIN_PASSWORD_FILE|NACOS_ADMIN_USERNAME|NACOS_ADMIN_PASSWORD_FILE|INITIAL_PLATFORM_PASSWORD_FILE) settings[$k]=$v;;
                *) fail '未知的 deploy.env 字段';;
            esac
        done < "$dest/deploy.env"
    fi
    [[ "$instance" =~ ^[a-z0-9][a-z0-9_-]{0,47}$ && "$timeout" =~ ^[1-9][0-9]{0,4}$ && "$interval" =~ ^[1-9][0-9]{0,3}$ && "$count" =~ ^[1-9][0-9]?$ && "$retain" =~ ^[0-9]{1,3}$ ]] || fail '实例设置无效'
    [[ -z "$identity" || -z "$passfile" ]] || fail 'deploy.env 凭据路径互斥'
}
snapshot() {
    local ids id
    ids=$(docker ps -aq --filter "label=com.docker.compose.project=$instance-app") || return 1
    for id in $ids; do
        docker inspect --format '{{index .Config.Labels "com.docker.compose.service"}} {{.Id}} {{.Image}} {{.State.Status}} {{with index .State "Health"}}{{.Status}}{{else}}none{{end}} {{.State.StartedAt}} {{index .Config.Labels "io.ingot.instance"}} {{index .Config.Labels "io.ingot.revision"}}' "$id" || return 1
    done
}
network_check() {
    local found owner
    found=$(docker network ls --filter "name=^${instance}-net$" --format '{{.Name}}') || return 1
    if [[ -z "$found" ]]; then
        [[ "$1" == create ]] || { echo missing; return; }
        docker network create --label "io.ingot.instance=$owner_id" "$instance-net" >/dev/null || return 1
    fi
    owner=$(docker network inspect -f '{{index .Labels "io.ingot.instance"}}' "$instance-net") || return 1
    [[ "$owner" == "$owner_id" ]] || { echo '实例网络所有权冲突' >&2; return 1; }
    echo owned
}
image_check() {
    local transport=$1 ref=$2 id=$3 arch=$4 path=$5 sum=$6
    [[ "$arch" == "$platform" && "$id" =~ ^sha256:[0-9a-f]{64}$ ]] || return 1
    if ! docker image inspect "$id" >/dev/null 2>&1; then
        if [[ "$transport" == offline ]]; then
            [[ ( "$path" =~ ^[a-f0-9]{64}/images/([a-z0-9_-]+/)?ingot-[a-z-]+\.tar$ || "$path" =~ ^[a-f0-9]{64}/middleware/(mysql|redis|minio|nacos|xxl-job)/images/(arm64|amd64)\.tar$ ) && "$(sha256sum < "$dest/artifacts/$path")" == "$sum  -" ]] || return 1
            docker load -i "$dest/artifacts/$path" >/dev/null || return 1
        else
            [[ "$transport" == online && "$ref" =~ @sha256:[a-f0-9]{64}$ ]] || return 1
            docker pull --platform "$arch" "$ref" >/dev/null || return 1
            [[ "$(docker image inspect -f '{{.Id}}' "$ref")" == "$id" ]] || return 1
        fi
    fi
    [[ "$(docker image inspect -f '{{.Id}} {{.Os}}/{{.Architecture}}' "$id")" == "$id $arch" ]]
}
port_check() {
    local port=$1 id hex bindings used=false
    [[ "$port" =~ ^[1-9][0-9]{0,4}$ && "$port" -le 65535 ]] || return 1
    local ids
    ids=$(docker ps -q) || return 1
    for id in $ids; do
        bindings=$(docker inspect -f '{{range .NetworkSettings.Ports}}{{range .}}{{println .HostPort}}{{end}}{{end}}' "$id") || return 1
        if [[ $'\n'"$bindings"$'\n' == *$'\n'"$port"$'\n'* ]]; then
            [[ "$(docker inspect -f '{{index .Config.Labels "io.ingot.instance"}} {{index .Config.Labels "com.docker.compose.service"}}' "$id")" == "$owner_id ingot-gateway" ]] || return 1
            used=true
        fi
    done
    $used && return 0
    hex=$(printf '%04X' "$port")
    local -a tables=(/proc/net/tcp)
    [[ ! -f /proc/net/tcp6 ]] || tables+=(/proc/net/tcp6)
    awk -v port="$hex" '$4=="0A" && substr($2,length($2)-3)==port {busy=1} END {exit busy}' "${tables[@]}"
}
ledger_apply() {
    local rec=$1 meta image config cfg action
    [[ "$rec" =~ ^deploy-[a-f0-9]{24}$ && ( "$op" == ledger-apply || -n "${bootstrap:-}" ) ]] || return 1
    [[ -f "$dest/releases/$rec/record.json" ]] || return 1
    meta=$(docker run --rm --pull=never --network none --read-only --cap-drop ALL --security-opt no-new-privileges \
        --user "$(id -u):$(id -g)" -v "$dest/releases/$rec/record.json:/record:ro" \
        --entrypoint python3 "$iid" -B -c \
        'import json; r=json.load(open("/record")); a=r["services"]["auth"]; print(a["image"]["imageId"]); print(a["config"])') || return 1
    image=$(printf '%s\n' "$meta" | sed -n '1p')
    config=$(printf '%s\n' "$meta" | sed -n '2p')
    [[ "$image" == sha256:* && "$config" =~ ^[0-9a-f]{64}$ ]] || return 1
    cfg="$dest/config/revisions/$config"
    [[ -d "$cfg/runtime" && -d "$cfg/nacos" ]] || return 1
    rm -f "$scratch/ledger.env" "$scratch/ledger.out"
    docker run --rm --pull=never --network "$instance-net" --read-only --cap-drop ALL --security-opt no-new-privileges \
        --user "$(id -u):$(id -g)" --tmpfs /tmp:rw,noexec,nosuid,mode=1777 \
        -v "$cfg:/cfg:ro" -v "$scratch:/out:rw" \
        -v "$pkg/services/runtime_env.py:/opt/ingot/runtime_env.py:ro" \
        --entrypoint python3 "$iid" -B /opt/ingot/ledger.py /out/ledger.env >"$scratch/ledger.out" || return 1
    if grep -q '^error ' "$scratch/ledger.out"; then
        head -n 1 "$scratch/ledger.out"
        return 0
    fi
    if [[ ! -s "$scratch/ledger.out" ]]; then echo skip; return 0; fi
    while IFS= read -r action; do
        [[ "$action" == initialize || "$action" == promote ]] || return 1
        docker run --rm --pull=never --network "$instance-net" --env-file "$scratch/ledger.env" \
            --entrypoint java "$image" \
            -Dloader.main=com.ingot.cloud.auth.ledger.LedgerAdministration -cp app.jar \
            org.springframework.boot.loader.launch.PropertiesLauncher "$action" >/dev/null || {
            echo 'error 账本维护失败，权威状态未改变'
            return 0
        }
    done <"$scratch/ledger.out"
    rm -f "$scratch/ledger.env"
    echo ok
}
# 只比对当前实例已挂载的原文件，不接受工具容器提供的宿主机路径。
field_match() {
    local service=$1 expected_hash=$2 cid source
    [[ "$service" =~ ^(iam|member)$ && "$expected_hash" =~ ^[a-f0-9]{64}$ ]] || return 1
    cid=$(docker ps -aq --filter "label=com.docker.compose.project=$instance-app" \
        --filter "label=com.docker.compose.service=ingot-$service" --filter "label=io.ingot.instance=$owner_id") || return 1
    [[ "$cid" =~ ^[a-f0-9]+$ ]] || return 1
    source=$(docker inspect --format '{{range .Mounts}}{{if and (eq .Destination "/run/ingot/field-keys.json") (eq .Type "bind") (not .RW)}}{{.Source}}{{end}}{{end}}' "$cid") || return 1
    [[ "$source" == /*/"$service.json" && -f "$source" && "$(realpath -- "$source")" == "$source" ]] || return 1
    if [[ "$(sha256sum < "$source")" == "$expected_hash  -" ]]; then echo matched; else echo mismatch; fi
}
dispatch() {
    local verb=$1; shift
    local rec=${1:-} svc=${2:-}
    case "$verb" in
        report) printf '%s\n' "$1" >&5;;
        observe) snapshot;;
        retire-audit)
            [[ "$rec" =~ ^[a-f0-9]{64}$ ]] || return 1
            local owned
            owned=$(docker ps -aq --no-trunc --filter "label=com.docker.compose.project=$instance-app" \
                --filter "label=com.docker.compose.service=ingot-audit" --filter "label=io.ingot.instance=$owner_id") || return 1
            [[ "$owned" == "$rec" ]] || return 1
            docker stop "$rec" >/dev/null && docker rm "$rec" >/dev/null || return 1;;
        field-match) field_match "$@";;
        port) port_check "$1";;
        network) network_check "$1";;
        maintenance) maintenance_run "$@";;
        component-up|component-status|component-fingerprint) component_action "$verb" "$@";;
        ledger) ledger_apply "$1";;
        image) image_check "$@";;
        pointer) if [[ -L "$dest/current" ]]; then readlink "$dest/current"; elif [[ -e "$dest/current" ]]; then return 1; fi;;
        pin)
            [[ "$rec" == "$expected" && "$rec" =~ ^[a-f0-9]{64}$ ]] || return 1
            printf '%s\n' "$rec" >"$scratch/bootstrap"
            install -m 600 "$scratch/bootstrap" "$dest/state/.bootstrap-new" && mv -fT "$dest/state/.bootstrap-new" "$dest/state/bootstrap" || return 1
            if [[ ! -e "$dest/deploy.sh" ]]; then
                install -m 700 "$pkg/services/installed.sh" "$dest/.entry-new" && mv -fT "$dest/.entry-new" "$dest/deploy.sh" || return 1
            fi;;
        activate)
            [[ "$rec" =~ ^deploy-[a-f0-9]{24}$ && -f "$dest/releases/$rec/verified.json" ]] || return 1
            ln -s "releases/$rec" "$dest/.current-$rec" || [[ "$(readlink "$dest/.current-$rec")" == "releases/$rec" ]] || return 1
            mv -fT "$dest/.current-$rec" "$dest/current";;
        compose)
            [[ "$rec" =~ ^deploy-[a-f0-9]{24}$ ]] || return 1
            local action=$2; shift 2
            local -a args=(docker compose --project-name "$instance-app" --env-file /dev/null -f "$dest/releases/$rec/compose.json")
            for svc in "$@"; do [[ "$svc" =~ ^ingot-(audit|auth|bff|gateway|iam|member|file|security)$ ]] || return 1; done
            case "$action" in
                config) "${args[@]}" config --quiet;;
                up) "${args[@]}" up -d --no-deps --pull never --no-build "$@" >/dev/null;;
                stop) "${args[@]}" stop "$@" >/dev/null;;
                restart) "${args[@]}" restart --no-deps "$@" >/dev/null;;
                logs) "${args[@]}" logs --tail 100 "$@" >&2;;
                *) return 1;;
            esac;;
        connect)
            # 仅输入配置解析出的地址清单。连接探测不接触配置或运行凭据。
            [[ ${#rec} -le 65536 ]] || return 1
            docker run -i --rm --pull=never --network "$instance-net" --read-only --cap-drop ALL --security-opt no-new-privileges \
                --user "$(id -u):$(id -g)" --entrypoint python3 "$iid" -B -c \
                'import sys;sys.path.insert(0,"/opt/ingot");from materials import connection_check;import json;connection_check(json.load(sys.stdin))' <<<"$rec";;
        backup)
            [[ -t 2 && -r /dev/tty ]] || return 1
            printf '确认已协调维护窗口（Nacos 需要独占），输入本次备份位置或空库快照引用：' >/dev/tty
            local backup; IFS= read -r backup </dev/tty && [[ -n "$backup" ]] && printf '%s' "$backup";;
        confirm)
            [[ -t 2 && -r /dev/tty ]] || return 1
            printf '确认执行计划 %s？请输入完整计划标识：' "$rec" >/dev/tty
            local reply; IFS= read -r reply </dev/tty && [[ "$reply" == "$rec" ]];;
        *) return 1;;
    esac
}
run_instance() {
    local mut=true
    case "$op" in check|status|logs) mut=false;; esac
    [[ "$op" == check || "$op" == install || "$op" == upgrade || -n "$installed" ]] || fail '请使用安装根稳定入口'
    if [[ -d "$dest" ]]; then
        [[ -O "$dest" ]] && (( (8#$(stat -c %a -- "$dest") & 077) == 0 )) || fail '安装根须属于当前用户且权限为 0700'
    elif [[ "$op" == install ]]; then mkdir -p -m 700 -- "$dest"
    elif [[ "$op" != check ]]; then fail '目标实例尚未安装'; fi
    [[ ! -e "$dest/deploy.sh" || -f "$dest/state/bootstrap" ]] || fail '安装根存在未知入口'
    load_settings
    owner_id=$(printf '%s\n%s\n%s\n' "$dest" "$env" "$instance" | sha256sum | cut -d' ' -f1)
    docker compose version --short >/dev/null || fail '需要 Docker Compose v2'
    local -a mounts=(-v "$pkg:/release:ro" --tmpfs /tmp:rw,noexec,nosuid,mode=1777)
    if [[ "$op" == check ]]; then mkdir -m 700 "$scratch/check"; mounts+=(-v "$scratch/check:/check-data:rw"); fi
    local d part perm
    for part in state artifacts releases config/revisions; do
        d="$dest/$part"; perm=ro
        [[ "$(realpath -m "$d")" == "$d" ]] || fail '实例目录含链接'
        if $mut; then mkdir -p -m 700 "$d"; perm=rw; fi
        if [[ -d "$d" ]]; then private_dir "$d"; fi
        if [[ ! -d "$d" ]]; then d="$scratch/empty"; mkdir -p "$d"; fi
        mounts+=(-v "$d:/instance/$part:$perm")
    done
    if $mut; then
        for part in data logs backups; do [[ "$(realpath -m "$dest/$part")" == "$dest/$part" ]] || fail '数据路径含链接'; mkdir -p -m 700 "$dest/$part"; private_dir "$dest/$part"; done
    fi
    local use_config=false
    if [[ -z "$installed" ]]; then
        if [[ "$mode" == external ]]; then
            [[ -z "$credential" ]] || fail '普通包不需要解密凭据'
            if [[ -n "$input" || "$op" == install || ( "$scope" != components && ! -L "$dest/current" ) ]]; then
                input=$(host_path "${input:-${configured:-config/input}}")
                [[ -d "$input" && "$input" == "$(realpath "$input")" ]] || fail '缺少已准备好的配置目录'
                mounts+=(-v "$input:/input:ro"); use_config=true
            fi
        else
            [[ -z "$input" ]] || fail '密文与显式外部配置不能同时选择'
            if [[ "$mode" == PUBLIC_KEY ]]; then
                [[ -z "$kind" || "$kind" == --identity ]] || fail '需要收件方私钥'
                credential=${credential:-$identity}
            else
                [[ -z "$kind" || "$kind" == --passphrase-file ]] || fail '需要口令文件'
                credential=${credential:-$passfile}
                if [[ -z "$credential" && -t 0 ]]; then
                    IFS= read -rs -p '交付口令：' value </dev/tty; echo >/dev/tty
                    credential="$scratch/once"; printf '%s' "$value" >"$credential"; unset value
                fi
            fi
            [[ -n "$credential" ]] || fail '缺少解密凭据'
            credential=$(host_path "$credential"); private_file "$credential"
            mounts+=(-v "$credential:/credential:ro"); use_config=true
        fi
    fi
    for part in proof acceptance approval; do
        d=${!part}
        if [[ -n "$d" ]]; then d=$(host_path "$d"); private_file "$d"; mounts+=(-v "$d:/$part:ro"); fi
    done
    local -a guard_args=()
    if [[ -n "${ci_approval:-}" ]]; then
        ci_approval=$(host_path "$ci_approval"); private_file "$ci_approval"
        mounts+=(-v "$ci_approval:/ci-approval:ro"); guard_args=(ci)
    fi
    # 两个单向管道只承载固定操作及脱敏结果。工具容器没有 Docker 套接字。
    mkfifo "$scratch/request" "$scratch/reply"
    local -a argv
    local -a bootstrap_env=()
    if [[ -n "${bootstrap:-}" ]]; then bootstrap_env=(-e INGOT_BOOTSTRAP=1); fi
    "${tool[@]}" -i --cidfile "$scratch/cid" "${bootstrap_env[@]}" "${mounts[@]}" --entrypoint python3 "$iid" -B /opt/ingot/instance.py \
        "$op" "$dest" "$env" "$instance" "$owner_id" "$expected" "$iid" "$platform" "$use_config" \
        "$service" "$target" "$plan" "$timeout" "$interval" "$count" "$retain" "${guard_args[@]}" <"$scratch/reply" >"$scratch/request" &
    child=$!
    exec 5>&1 3>"$scratch/reply" 4<"$scratch/request"
    local verb nargs arg i code size
    while IFS= read -r -d '' verb <&4; do
        IFS= read -r -d '' nargs <&4 && [[ "$nargs" =~ ^[0-9]{1,2}$ ]] || fail '工具协议错误'
        argv=()
        for ((i=0;i<nargs;i++)); do IFS= read -r -d '' arg <&4 || fail '工具响应不完整'; argv+=("$arg"); done
        code=0
        # 将诊断与返回值分离，防止 Docker 配置/凭据出现在协议及日志中。
        if [[ "$verb" == compose && "${argv[1]:-}" == logs ]]; then
            dispatch "$verb" "${argv[@]}" >"$scratch/result" || code=$?
        else
            dispatch "$verb" "${argv[@]}" >"$scratch/result" 2>"$scratch/diagnostic" || code=$?
        fi
        size=$(wc -c <"$scratch/result")
        printf '%s\n%d\n' "$code" "$size" >&3; cat "$scratch/result" >&3
    done
    exec 3>&- 4<&-
    local status=0; wait "$child" || status=$?; child=
    return "$status"
}
