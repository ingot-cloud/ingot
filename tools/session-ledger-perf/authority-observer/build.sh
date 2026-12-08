#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 2 || $(basename "$1") != "byte-buddy-1.17.8.jar" ]]; then
  echo 'Usage: bash build.sh /path/to/byte-buddy-1.17.8.jar NEW_OUTPUT_DIRECTORY' >&2
  exit 2
fi

source_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
dependency=$(cd "$(dirname "$1")" && pwd)/$(basename "$1")
output_dir=$2
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
mkdir "$scratch/classes"
javac --release 21 -classpath "$dependency" -d "$scratch/classes" "$source_dir"/src/com/ingot/perf/*.java
cat > "$scratch/MANIFEST.MF" <<'MANIFEST'
Manifest-Version: 1.0
Premain-Class: com.ingot.perf.AuthorityAgent
Class-Path: byte-buddy-1.17.8.jar

MANIFEST
jar --create --file "$scratch/authority-observer.jar" --manifest "$scratch/MANIFEST.MF" -C "$scratch/classes" .
mkdir "$output_dir"
cp "$dependency" "$scratch/authority-observer.jar" "$source_dir/authority.jfc" "$output_dir/"
printf 'Authority observer packaged in %s\n' "$output_dir"
