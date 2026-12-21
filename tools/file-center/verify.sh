#!/usr/bin/env bash
# FC1 隔离验收。需两个同级检出、Docker、JDK 21、Node 22、OpenSSL、Chrome 和已安装的前端依赖。
set -euo pipefail
umask 077
cd "$(dirname "$0")/../.."
admin=$(cd "${1:-../ingot-admin}" && pwd)
[[ -f "$admin/scripts/verify-file-center-browser.mjs" ]]
export FC1_DIR
FC1_DIR=$(mktemp -d /tmp/ingot-fc1-verify.XXXXXXXX)
x=$FC1_DIR
export FC1_NAME FC1_TEST_ACCESS FC1_TEST_KEY FC1_SESSION FC1_MOCK_TOKEN FC1_EDGE_SECRET
FC1_NAME=ingot-fc-$(openssl rand -hex 4)
FC1_TEST_ACCESS=$(openssl rand -hex 8)
FC1_TEST_KEY=$(openssl rand -hex 20)
FC1_SESSION=$(openssl rand -hex 18)
FC1_MOCK_TOKEN=$(openssl rand -hex 32)
FC1_EDGE_SECRET=$(openssl rand -hex 32)
site=
gateway=
containers=()
cleanup() {
    [[ -z "$site" ]] || kill "$site" 2>/dev/null || true
    [[ -z "$gateway" ]] || kill "$gateway" 2>/dev/null || true
    if (( ${#containers[@]} )); then
        docker rm -fv "${containers[@]}" >/dev/null 2>&1 || true
    fi
    rm -rf "$x"
}
trap cleanup EXIT
trap 'exit 130' INT TERM
python3 - <<'PY'
import socket
for port in range(19410, 19416):
    with socket.socket() as s:
        s.setsockopt(socket.SOL_SOCKET,socket.SO_REUSEADDR,1)
        s.bind(("127.0.0.1", port))
PY
./gradlew --offline -I tools/file-center/classpath.gradle :ingot-service:ingot-gateway:fcClasspath \
    :ingot-service:ingot-file:ingot-file-provider:fcClasspath >"$x/gradle.log"
container() {
    local id
    id=$(docker run -d --name "$FC1_NAME-$1" "${@:2}")
    containers+=("$id")
}
wait_port() {
    local n
    for n in {1..90}; do
        if curl -sk --max-time 2 "$1" >/dev/null; then return; fi
        sleep 1
    done
    echo "隔离服务未启动 $1" >&2
    exit 1
}
export MYSQL_ROOT_PASSWORD="$FC1_TEST_KEY" MINIO_ROOT_USER="$FC1_TEST_ACCESS" MINIO_ROOT_PASSWORD="$FC1_TEST_KEY"
export RUSTFS_ACCESS_KEY="$FC1_TEST_ACCESS" RUSTFS_SECRET_KEY="$FC1_TEST_KEY" MYSQL_PWD="$FC1_TEST_KEY"
container mysql -p 127.0.0.1:19412:3306 -e MYSQL_ROOT_PASSWORD -e MYSQL_DATABASE=fc1_p1 mysql:8.4
container minio -p 127.0.0.1:19410:9000 -e MINIO_ROOT_USER -e MINIO_ROOT_PASSWORD \
    "${FC1_MINIO_IMAGE:-docker-registry.ingotcloud.top/minio/minio:RELEASE.2025-04-22T22-12-26Z}" server /data
container rustfs -p 127.0.0.1:19411:9000 -e RUSTFS_ACCESS_KEY -e RUSTFS_SECRET_KEY \
    -e RUSTFS_VOLUMES=/data "${FC1_RUSTFS_IMAGE:-rustfs/rustfs:latest}"
for n in {1..60}; do
    docker exec -e MYSQL_PWD "$FC1_NAME-mysql" mysql -h127.0.0.1 -uroot fc1_p1 -e 'SELECT 1' >/dev/null 2>&1 && break
    sleep 1
done
for n in 1 2; do
    docker exec -i -e MYSQL_PWD "$FC1_NAME-mysql" mysql -uroot fc1_p1 < databases/init/file.sql
done
mkdir "$x/certs" "$x/web"
printf 'FC1' >"$x/web/index.html"
chmod 755 "$x/web"
chmod 644 "$x/web/index.html"
(
    cd "$x/certs"
    openssl req -new -x509 -newkey rsa:2048 -nodes -keyout ca.key -out ca.crt -subj /CN=FC1-test -days 1
    echo 'subjectAltName=DNS:fc1-private,IP:127.0.0.1' >san
    for peer in client server; do
        openssl req -newkey rsa:2048 -nodes -keyout "$peer.key" -out "$peer.csr" -subj "/CN=$peer"
        openssl x509 -req -in "$peer.csr" -CA ca.crt -CAkey ca.key -CAcreateserial -out "$peer.crt" -days 1 -extfile san
    done
    rm ca.key
    printf 'proxy_set_header X-FC-Edge "%s";\n' "$FC1_EDGE_SECRET" >proof.inc
) 2>"$x/certs.log"
cp "$admin/deploy/nginx/"{edge.inc,file.locations.conf,file.h1.conf} "$x/certs/"
java -cp "$(cat "$x/ingot-gateway.cp")" com.ingot.cloud.gateway.filter.IsolatedFileGateway >"$x/gateway.log" 2>&1 &
gateway=$!
wait_port http://127.0.0.1:19415/
if [[ $(uname -s) == Linux ]]; then docker_host_args="--add-host host.docker.internal:host-gateway"; fi
for driver in minio rustfs; do
    port=19410
    if [[ $driver == rustfs ]]; then port=19411; fi
    wait_port "http://127.0.0.1:$port/"
    FC1_DRIVER=$(echo "$driver" | tr '[:lower:]' '[:upper:]') java -cp "$(cat "$x/ingot-file-provider.cp")" \
        com.ingot.cloud.file.IsolatedFileSite >"$x/file.log" 2>&1 &
    site=$!
    wait_port http://127.0.0.1:19414/
    cat >"$x/default.conf" <<'NGINX'
include /etc/nginx/fc1/file.h1.conf;
log_format fc1_status 'fc1-storage $status $upstream_status';
upstream fc1_private { server 127.0.0.1:9443; }
upstream ingot_gateway { server host.docker.internal:19415; }
upstream ingot_file { server host.docker.internal:19414; }
server {
    listen 19413 ssl;
    server_name 127.0.0.1;
    ssl_certificate /etc/nginx/fc1/server.crt;
    ssl_certificate_key /etc/nginx/fc1/server.key;
    if ($http_host != "127.0.0.1:19413") { return 421; }
    root /usr/share/nginx/html;
    location /files/ { return 404; }
    location /_ingot_file/ { return 404; }
    location ^~ /inner/file/ { return 404; }
    location ^~ /api/inner/file/ { return 404; }
    include /etc/nginx/fc1/file.locations.conf;
    location / { try_files $uri $uri/ /index.html; }
}
NGINX
    echo "upstream blobtest { server host.docker.internal:$port; }" >>"$x/default.conf"
    sed "s|@FILE_GATEWAY@|host.docker.internal:19415|g;s|@STORAGE_ORIGIN@|http://blobtest|g;s|@STORAGE_HOST@|127.0.0.1:$port|g;s|access_log off;|access_log /dev/stdout fc1_status;|" \
        "$admin/deploy/nginx/file.private.conf.template" >>"$x/default.conf"
    container "$driver-edge" -p 127.0.0.1:19413:19413 ${docker_host_args:-} \
        -v "$x/default.conf:/etc/nginx/conf.d/default.conf:ro" -v "$x/certs:/etc/nginx/fc1:ro" \
        -v "$x/web:/usr/share/nginx/html:ro" nginx:stable-alpine
    wait_port https://127.0.0.1:19413/
    docker exec "$FC1_NAME-$driver-edge" nginx -t
    [[ $(curl -sk -o /dev/null -w '%{http_code}' -H 'Host: wrong.test' https://127.0.0.1:19413/) == 421 ]]
    [[ $(curl -s -o /dev/null -w '%{http_code}' -X POST http://127.0.0.1:19415/inner/file/v1/transfer-checks) == 404 ]]
    echo "FC1 $driver"
    if ! (cd "$admin" && FC1_ADAPTER=$driver FC1_TEST_OUTAGE=1 node scripts/verify-file-center-browser.mjs); then
        docker logs "$FC1_NAME-$driver-edge" 2>&1 | grep '^fc1-storage ' | tail -6 || true
        exit 1
    fi
    docker stop "$FC1_NAME-$driver-edge" >/dev/null
    kill "$site"
    wait "$site" || true
    site=
done
awk '/^FC1 / {if ($3=="PUT" || ($2=="preflight" && $4>0)) exit 1; if ($2=="preflight") n++} END {if (!n) exit 1}' "$x/gateway.log"
# 每个驱动有 11 个健康批次和一个切换身份时被取消的在途批次。
awk '/^FC1-BATCH / {if ($2<=0 || $2>65536 || $3>0) bad=1; n++} END {print "FC1 Gateway batches", n; if (bad || n<22 || n>24) exit 1}' "$x/gateway.log"
echo "FC1 双存储和无正文预检通过"
