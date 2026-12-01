#!/usr/bin/env bash
# Run on the Nginx host after publishing the frontend and starting the services.
set -euo pipefail

nginx_dir=${NGINX_DIR:-/opt/docker/nginx}
site=beauty.19271949.xyz
config_dir="$nginx_dir/conf.d"
target="$config_dir/beauty.conf"
template="$(cd "$(dirname "$0")" && pwd)/beauty.conf"
compose=(docker compose -f "$nginx_dir/compose.yml")
port=${NGINX_HTTPS_PORT:-443}
[[ -f "$template" && -d "$config_dir" && -f "$nginx_dir/compose.yml" ]]
exec 9>"$config_dir/.beauty-install.lock"
flock -x 9

# Read through the actual container mounts; an absolute current symlink must resolve there.
index_hash="$("${compose[@]}" exec -T nginx sha256sum "/srv/www/$site/current/public/index.html")"
index_hash=${index_hash%% *}
"${compose[@]}" exec -T nginx nginx -t

candidate=$(mktemp "$config_dir/.beauty-new.XXXXXX")
backup=''
installed=false
finish() {
    rc=$?
    trap - EXIT
    if (( rc != 0 )) && [[ $installed == true ]]; then
        if [[ -n "$backup" ]]; then
            mv -f -- "$backup" "$target"
        else
            rm -f -- "$target"
        fi
        echo "新站点未通过校验，已还原站点配置，正在重载。" >&2
        "${compose[@]}" exec -T nginx nginx -t && "${compose[@]}" exec -T nginx nginx -s reload
    fi
    rm -f -- "$candidate"
    exit "$rc"
}
trap finish EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

install -m 0644 "$template" "$candidate"
if ! cmp -s "$candidate" "$target"; then
    if [[ -f "$target" ]]; then
        backup=$(mktemp "$config_dir/.beauty-backup.XXXXXX")
        cp -p -- "$target" "$backup"
    fi
    installed=true
    mv -f -- "$candidate" "$target"
fi
"${compose[@]}" exec -T nginx nginx -t
"${compose[@]}" exec -T nginx nginx -s reload

# Only the local origin is tested here. Cloudflare origin certificates are not public Web PKI.
probe=(curl -kfsS --noproxy '*' --max-time 5 --resolve "$site:$port:127.0.0.1")
for attempt in {1..10}; do
    if observed=$("${probe[@]}" "https://$site:$port/index.html" | sha256sum) &&
        [[ ${observed%% *} == "$index_hash" ]] &&
        "${probe[@]}" "https://$site:$port/api/health" -o /dev/null; then
        echo "$site 首页内容与后端健康接口均已通过源站校验。"
        if [[ -n "$backup" ]]; then echo "上一版站点配置存放于 $backup"; fi
        exit 0
    fi
    sleep 1
done
echo "源站首页或后端健康接口校验失败。" >&2
exit 1
