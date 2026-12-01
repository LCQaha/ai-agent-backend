#!/bin/sh
set -eu
cd "$(dirname "$0")"
export BEAUTY_DATA_NETWORK="${BEAUTY_DATA_NETWORK:-ai-beauty-data}"
export BEAUTY_EDGE_NETWORK="${BEAUTY_EDGE_NETWORK:-app-net}"
export BEAUTY_RUSTFS_VOLUME="${BEAUTY_RUSTFS_VOLUME:-ai-beauty-rustfs-data}"
export BEAUTY_SECRETS_DIR="${BEAUTY_SECRETS_DIR:-/opt/secrets/beauty}"
for key in RUSTFS_ACCESS_KEY RUSTFS_SECRET_KEY AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY; do
    if [ ! -s "$BEAUTY_SECRETS_DIR/$key" ]; then
        echo "缺少凭据文件 $BEAUTY_SECRETS_DIR/$key" >&2
        exit 1
    fi
done
docker network inspect "$BEAUTY_EDGE_NETWORK" >/dev/null
if ! docker network inspect "$BEAUTY_DATA_NETWORK" >/dev/null 2>&1; then
    docker network create --internal "$BEAUTY_DATA_NETWORK" >/dev/null
fi
docker volume create "$BEAUTY_RUSTFS_VOLUME" >/dev/null
docker compose -f compose.yml up -d --wait --wait-timeout 160 rustfs
docker compose -f compose.yml run --rm --no-deps init
