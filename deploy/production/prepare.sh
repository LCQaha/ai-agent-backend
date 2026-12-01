#!/usr/bin/env bash
set -euo pipefail
secrets=${BEAUTY_SECRETS_DIR:-/opt/secrets/beauty}
install -d -m 0700 "$secrets"
# The host directory is private; only individually selected files are mounted into each service.
for name in POSTGRES_PASSWORD KB_DB_PASSWORD RUSTFS_ACCESS_KEY RUSTFS_SECRET_KEY AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY; do
    file="$secrets/$name"
    if [[ -e "$file" ]]; then
        [[ -s "$file" ]] || { echo "已有文件为空，请核对 $file" >&2; exit 1; }
        continue
    fi
    size=32
    case "$name" in *ACCESS_KEY_ID|RUSTFS_ACCESS_KEY) size=10;; esac
    tmp=$(mktemp "$secrets/.prepare.XXXXXX")
    trap 'rm -f "$tmp"' EXIT
    openssl rand -hex "$size" > "$tmp"
    chmod 0444 "$tmp"
    ln "$tmp" "$file"
    rm -f "$tmp"
    trap - EXIT
done
echo "数据库与对象存储凭据已就位。"
