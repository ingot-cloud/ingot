#!/bin/bash
set -euo pipefail
reject() { echo "$1" >&2; exit 1; }
ident() { [[ "$1" =~ ^[A-Za-z0-9_-]{1,64}$ ]] || reject "数据库名或账号无效"; }
secret() { [[ -n "$1" && "$1" != *$'\n'* && "$1" != *$'\r'* && "$1" != *\'* && "$1" != *\"* && "$1" != *\`* && "$1" != *\\* ]] || reject "口令为空或含有引号、反斜杠"; }
ident "${NACOS_DB_USER:?}"
ident "${INGOT_DB_USER:?}"
ident "${NACOS_DATABASE:-ingot_nacos_config}"
secret "${MYSQL_ROOT_PASSWORD:?}"
secret "${NACOS_DB_PASSWORD:?}"
secret "${INGOT_DB_PASSWORD:?}"
cnf=$(mktemp)
chmod 600 "$cnf"
printf '[client]\nuser=root\npassword=%s\n' "$MYSQL_ROOT_PASSWORD" >"$cnf"
mysql=(mysql --defaults-extra-file="$cnf" --protocol=socket)
cleanup() { rm -f "$cnf"; }
trap cleanup EXIT
"${mysql[@]}" -e "CREATE DATABASE IF NOT EXISTS \`${NACOS_DATABASE}\` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci"
"${mysql[@]}" "$NACOS_DATABASE" < /opt/nacos-schema.sql
sql="CREATE USER IF NOT EXISTS '${NACOS_DB_USER}'@'%' IDENTIFIED BY '${NACOS_DB_PASSWORD}'; GRANT ALL PRIVILEGES ON \`${NACOS_DATABASE}\`.* TO '${NACOS_DB_USER}'@'%';"
sql+="CREATE USER IF NOT EXISTS '${INGOT_DB_USER}'@'%' IDENTIFIED BY '${INGOT_DB_PASSWORD}';"
IFS=, read -r -a names <<<"${INGOT_DATABASES:-ingot_iam,ingot_auth,ingot_member,ingot_security,ingot_file}"
for name in "${names[@]}"; do
    ident "$name"
    sql+="CREATE DATABASE IF NOT EXISTS \`${name}\` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci; GRANT ALL PRIVILEGES ON \`${name}\`.* TO '${INGOT_DB_USER}'@'%';"
done
sql+="FLUSH PRIVILEGES;"
"${mysql[@]}" -e "$sql"
