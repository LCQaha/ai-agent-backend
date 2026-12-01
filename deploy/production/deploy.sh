#!/usr/bin/env bash
set -euo pipefail
version=${1:?用法: deploy.sh 0.1.0 发布物目录}
[[ $version =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "无效的发布版本" >&2; exit 2; }
assets=$(cd "${2:?缺少发布物目录}" && pwd)
kit=$(cd "$(dirname "$0")" && pwd)
runtime=${BEAUTY_RUNTIME_DIR:-/opt/docker/beauty}
releases=${BEAUTY_BACKEND_RELEASES:-/srv/beauty-backend/releases}
site=${BEAUTY_SITE_ROOT:-/srv/www/beauty.19271949.xyz}
cfg="$runtime/runtime.env"
test -s "$cfg" || { echo "缺少 $cfg" >&2; exit 1; }
[[ "$kit" == "$runtime/kits/v$version" ]] || { echo "请使用 $runtime/kits/v$version/deploy.sh" >&2; exit 1; }
install -d -m 0755 "$runtime" "$releases" "$site/release"
# Keep deployments serialized. The OS releases this lock even if the process exits.
exec 9>"$runtime/deploy.lock"
flock -n 9 || { echo "已有发布任务正在执行" >&2; exit 1; }
jar=beauty-backend-$version.jar
web=beauty-web-$version.tgz
(cd "$assets" && sha256sum --strict -c SHA256SUMS && test -s "$jar" && test -s "$web")
assert_digest() {
    local expected=$1 file=$2
    [[ $(sha256sum "$file" | cut -d' ' -f1) == "$expected" ]] || { echo "版本文件内容不符 $file" >&2; exit 1; }
}
jar_sha=$(sha256sum "$assets/$jar" | cut -d' ' -f1)
web_sha=$(sha256sum "$assets/$web" | cut -d' ' -f1)
release="$releases/v$version"
install -d -m 0755 "$release"
if [[ -e "$release/$jar" ]]; then assert_digest "$jar_sha" "$release/$jar"; else
    install -m 0644 "$assets/$jar" "$release/$jar.tmp"
    mv "$release/$jar.tmp" "$release/$jar"
fi
build=$(mktemp -d "$runtime/.build.XXXXXXXX")
stage=$(mktemp -d "$site/release/.stage.XXXXXXXX")
trap 'rm -rf "$build" "$stage"' EXIT
if [[ -d "$site/release/v$version" ]]; then
    [[ $(cat "$site/release/v$version/.asset-sha") == "$web_sha" ]]
else
    chmod 0755 "$stage"
    mkdir "$stage/public"
    tar --no-same-owner -xzf "$assets/$web" -C "$stage/public"
    test -s "$stage/public/index.html"
    chmod -R a+rX "$stage/public"
    echo "$web_sha" > "$stage/.asset-sha"
    mv "$stage" "$site/release/v$version"
fi

image=beauty-backend:v$version
if docker image inspect "$image" >/dev/null 2>&1; then
    label=$(docker image inspect --format '{{ index .Config.Labels "xyz.19271949.beauty.jar-sha256" }}' "$image")
    [[ "$label" == "$jar_sha" ]] || { echo "本机同版本镜像与 JAR 不一致" >&2; exit 1; }
else
    cp "$kit/backend/Dockerfile" "$kit/backend/entrypoint.sh" "$build/"
    cp "$release/$jar" "$build/app.jar"
    docker build --build-arg RUNTIME_IMAGE="eclipse-temurin:21-jre-jammy@sha256:a1f290685211bdddc1bae17d9de360807e6e2c21db84111d9420416786905e9c" \
      --label "xyz.19271949.beauty.jar-sha256=$jar_sha" --tag "$image" "$build"
fi
run_backend() {
    local v=$1
    local files=(-f "$runtime/kits/v$v/compose.yml")
    [[ ! -f "$runtime/compose.override.yml" ]] || files+=(-f "$runtime/compose.override.yml")
    APP_IMAGE="beauty-backend:v$v" docker compose --env-file "$cfg" "${files[@]}" up -d --wait --wait-timeout 180 backend
}
old=
[[ ! -s "$runtime/active-version" ]] || old=$(cat "$runtime/active-version")
# All fallible setup precedes cutover; retain the earlier image, kit, and document root for rollback.
rollback() {
    if [[ -n "$old" && "$old" != "$version" ]]; then
        echo "回切后端 v$old" >&2
        run_backend "$old"
        ln -sfn "$site/release/v$old" "$site/.beauty-next"
        mv -Tf "$site/.beauty-next" "$site/current"
    fi
}
if ! run_backend "$version"; then rollback; exit 1; fi
if ! (set -e
    ln -sfn "$site/release/v$version" "$site/.beauty-next" &&
    mv -Tf "$site/.beauty-next" "$site/current" &&
    echo "$version" > "$runtime/.version-next" &&
    mv "$runtime/.version-next" "$runtime/active-version"
); then rollback; exit 1; fi
echo "后端健康检查通过，前端 current 已切换至 v$version。"
