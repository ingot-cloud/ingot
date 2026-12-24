# 固定 Docker 调度操作。维护凭据只注入本次所选数据库或 Nacos 的临时容器。
mount_pair() {
    local prefix=$1 alias=$2 userkey=${1}_ADMIN_USERNAME filekey=${1}_ADMIN_PASSWORD_FILE
    local user=${settings[$userkey]:-} password=${settings[$filekey]:-}
    if [[ -n "$user$password" ]]; then
        [[ -n "$user" && -n "$password" ]] || fail '维护凭据覆盖必须成对配置'
        password=$(host_path "$password"); private_file "$password"
        private+=(-e "${alias}_USERNAME=$user" -v "$password:/credential-${alias,,}:ro")
    fi
}
maintenance_run() {
    local kind=$1 service=$2 bundle=$3 revision=$4 record=$5 bff=$6 imports=$7 request=$8
    local source="$dest/artifacts/$bundle" cfg="$dest/config/revisions/$revision" bff_cfg="$dest/config/revisions/$bff"
    if [[ "$op" == check && "$record" == check ]]; then
        source=$pkg; cfg="$scratch/check/$revision"
        if [[ "$bff" == "$revision" ]]; then bff_cfg=$cfg; fi
    else [[ "$record" =~ ^deploy-[a-f0-9]{24}$ && "$bundle" =~ ^[a-f0-9]{64}$ ]] || return 1; fi
    [[ "$revision" =~ ^[0-9a-f]{64}$ &&
       "$service" =~ ^(audit|auth|iam|member|file|security|bff|gateway)$ ]] || return 1
    local -a private=() snapshots=()
    local field rel
    IFS=, read -r -a snapshots <<<"$imports"
    for field in "${snapshots[@]}"; do
        [[ "$field" =~ ^in-[a-z-]+\.yml$ ]] || return 1
        rel="nacos/${env^^}_GROUP/$field"
        [[ -f "$cfg/$rel" ]] || return 1
        private+=(-v "$cfg/$rel:/cfg/$rel:ro")
    done
    for rel in runtime/common.env "runtime/$service.env"; do
        private+=(-v "$cfg/$rel:/cfg/$rel:ro")
    done
    if [[ "$kind" == db && "$service" == audit && -f "$cfg/managed-audit-user" ]]; then
        private+=(-v "$cfg/managed-audit-user:/cfg/managed-audit-user:ro")
    fi
    if [[ "$kind" == db && "$service" == iam ]]; then
        private+=(-v "$cfg/compose.env:/cfg/compose.env:ro")
    fi
    if [[ "$kind" == db ]]; then
        local prefix="DB_${service^^}"
        if [[ -n "${settings[${prefix}_ADMIN_USERNAME]:-}${settings[${prefix}_ADMIN_PASSWORD_FILE]:-}" ]]; then
            mount_pair "$prefix" DB
        else mount_pair DB DB; fi
        if [[ "$bff" != - ]]; then
            [[ "$bff" =~ ^[0-9a-f]{64}$ ]] || return 1
            private+=(-v "$bff_cfg/nacos/${env^^}_GROUP/in-bff-apps.yml:/bff-apps:ro")
        fi
        if [[ ( "$op" == db-apply || -n "${bootstrap:-}" ) && "$service" == iam && -n "${settings[INITIAL_PLATFORM_PASSWORD_FILE]:-}" ]]; then
            local f; f=$(host_path "${settings[INITIAL_PLATFORM_PASSWORD_FILE]}"); private_file "$f"
            private+=(-v "$f:/initial-password:ro")
        fi
    elif [[ "$kind" == nacos ]]; then
        mount_pair NACOS NACOS
        if [[ "$op" == nacos-apply || -n "${bootstrap:-}" ]]; then
            mkdir -p -m 700 "$dest/backups/$record"; private_dir "$dest/backups/$record"
            private+=(-v "$dest/backups/$record:/backup:rw")
        fi
    else return 1; fi
    docker run --rm -i --pull=never --network "$instance-net" --read-only --cap-drop ALL --security-opt no-new-privileges \
        --user "$(id -u):$(id -g)" --tmpfs /tmp:rw,noexec,nosuid,mode=1777 "${private[@]}" \
        -v "$source:/release:ro" \
        --entrypoint python3 "$iid" -B /opt/ingot/maintenance.py <<<"$request"
}
component_action() {
    local action=$1 rec=$2 name=$3
    [[ "$rec" =~ ^deploy-[0-9a-f]{24}$ && "$name" =~ ^(mysql|redis|nacos|minio|xxl-job)$ ]] || return 1
    local doc="$dest/releases/$rec/middleware-$name.json" vars="$dest/config/middleware/$name.env"
    local container ids wanted actual own running signature source
    [[ -f "$doc" ]] || return 1
    if [[ -e "$vars" ]]; then private_file "$vars"; else vars=/dev/null; fi
    local -a compose=(docker compose --project-name "$instance-middleware" --env-file "$vars" -f "$doc")
    ids=$(docker ps -aq --filter "label=com.docker.compose.project=$instance-middleware") || return 1
    container=
    for id in $ids; do
        own=$(docker inspect -f '{{index .Config.Labels "io.ingot.instance"}}' "$id") || return 1
        [[ "$own" == "$owner_id" ]] || return 1
        if [[ "$(docker inspect -f '{{index .Config.Labels "com.docker.compose.service"}}' "$id")" == "$name" ]]; then
            [[ -z "$container" ]] || return 1
            container=$id
        fi
    done
    "${compose[@]}" config --quiet || return 1
    local fingerprint config_hash runtime_identity overlay
    config_hash=$("${compose[@]}" config --format json | sha256sum) || return 1
    config_hash=${config_hash%% *}
    runtime_identity=missing
    local data="$dest/data/middleware/$name"
    if [[ -z "$container" && ( -e "$data" || -L "$data" ) ]]; then
        # 容器缺失不等于数据目录全新。旧目录只允许人工核实后复用。
        runtime_identity=retained
    fi
    if [[ -n "$container" ]]; then
        runtime_identity=$(docker inspect -f '{{.Id}} {{.State.StartedAt}} {{.Image}} {{index .Config.Labels "io.ingot.component-config"}}' "$container") || return 1
    fi
    fingerprint=$(printf '%s\n%s' "$config_hash" "$runtime_identity" | sha256sum) || return 1
    fingerprint=${fingerprint%% *}
    if [[ "$action" == component-fingerprint ]]; then echo "$fingerprint"
    elif [[ "$action" == component-up ]]; then
        [[ ( "$op" == middleware-apply || -n "${bootstrap:-}" ) && "$fingerprint" == "${4:-}" ]] || return 1
        # config --hash 与 up 对 env_file 的展开会因 Compose 版本而异，保存实际展开编排的摘要。
        printf -v overlay '{"services":{"%s":{"labels":{"io.ingot.component-config":"%s"}}}}' "$name" "$config_hash"
        "${compose[@]}" -f - up -d --no-deps --pull never --no-build --wait --wait-timeout "$timeout" "$name" <<<"$overlay" >/dev/null
    elif [[ -z "$container" ]]; then echo "$runtime_identity"
    else
        wanted=$("${compose[@]}" config --images) || return 1
        actual=$(docker inspect -f '{{.Image}}' "$container") || return 1
        signature=$(docker inspect -f '{{index .Config.Labels "io.ingot.component-config"}}' "$container") || return 1
        running=$(docker inspect -f '{{.State.Running}} {{with index .State "Health"}}{{.Status}}{{end}}' "$container") || return 1
        if [[ "$wanted" != "$actual" || "$config_hash" != "$signature" ]]; then echo changed
        elif [[ "$running" != 'true ' && "$running" != 'true healthy' ]]; then echo stopped
        else echo unchanged; fi
    fi
}
