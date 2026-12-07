#!/usr/bin/env bash
set -euo pipefail
root=$(cd -P -- "$(dirname -- "$0")" && pwd)
IFS= read -r source_id < "$root/state/bootstrap"
[[ "$source_id" =~ ^[a-f0-9]{64}$ ]]
if (($# == 0)); then set -- status; fi
exec bash "$root/artifacts/$source_id/deploy.sh" "$@" --installed-root "$root"
