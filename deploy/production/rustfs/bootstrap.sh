#!/bin/sh
set -eu
umask 077
RC_CONFIG_DIR=$(mktemp -d)
export RC_CONFIG_DIR
trap 'rm -rf "$RC_CONFIG_DIR"' EXIT
endpoint=http://rustfs:9000
bucket=ai-agent-kb
policy=ai-beauty-imports
root_id=$(cat /run/secrets/RUSTFS_ACCESS_KEY)
root_secret=$(cat /run/secrets/RUSTFS_SECRET_KEY)
app_id=$(cat /run/secrets/AWS_ACCESS_KEY_ID)
app_secret=$(cat /run/secrets/AWS_SECRET_ACCESS_KEY)
if [ "$root_id" = "$app_id" ]; then
    echo '存储管理员与应用需要不同的账号。' >&2
    exit 1
fi
rc alias set admin "$endpoint" "$root_id" "$root_secret" >/dev/null
if rc --json admin user info admin "$app_id" > "$RC_CONFIG_DIR/user.json" 2> "$RC_CONFIG_DIR/error.json"; then
    jq -e --arg p "$policy" '.status == "enabled" and (.memberOf | length) == 0 and ((.policies // []) - [$p] | length) == 0' \
        "$RC_CONFIG_DIR/user.json" >/dev/null || { echo '应用账号已用于其他策略或组，请提供专用账号。' >&2; exit 1; }
else
    # rc can write structured failures to stdout or stderr. Never reset an existing user's secret.
    cat "$RC_CONFIG_DIR/user.json" "$RC_CONFIG_DIR/error.json" | jq -se 'any(.[]; .details.type == "not_found")' >/dev/null || {
        echo 'RustFS 无法确认应用账号状态。' >&2
        exit 1
    }
    rc admin user add admin "$app_id" "$app_secret" >/dev/null
fi
rc bucket create --ignore-existing --with-versioning "admin/$bucket" >/dev/null
rc bucket version enable "admin/$bucket" >/dev/null
rc bucket anonymous set private "admin/$bucket" >/dev/null
rc admin policy create admin "$policy" /setup/app-policy.json >/dev/null
rc admin policy attach admin "$policy" --user "$app_id" >/dev/null
rc --json bucket version info "admin/$bucket" | jq -e '.enabled == true' >/dev/null
rc --json bucket anonymous get "admin/$bucket" | jq -e '.permission == "private"' >/dev/null
curl -fsS -o /dev/null --aws-sigv4 aws:amz:us-east-1:s3 --user "$app_id:$app_secret" \
    "$endpoint/$bucket?versions&prefix=imports%2Fhealthcheck%2F&max-keys=1"
echo 'RustFS 就绪：ai-agent-kb 已启用版本控制，应用账号可列出 imports/ 下的版本。'
