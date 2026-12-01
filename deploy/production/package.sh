#!/usr/bin/env bash
set -euo pipefail
version=${1:?用法: package.sh 0.1.0 输出目录}
[[ $version =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "版本格式应为 0.1.0" >&2; exit 2; }
dest=${2:?指定一个新目录保存三件发布物与校验清单}
mkdir -p "$(dirname "$dest")"
dest=$(cd "$(dirname "$dest")" && pwd)/$(basename "$dest")
[[ ! -e "$dest" ]] || { echo "输出路径已存在 $dest" >&2; exit 1; }
kit=$(cd "$(dirname "$0")" && pwd)
backend=$(cd "$kit/../.." && pwd)
front=${BEAUTY_FRONT_SOURCE:-"$(dirname "$backend")/ai-agent-front"}
tmp=$(mktemp -d)
out=$(mktemp -d "$(dirname "$dest")/.beauty-release.XXXXXXXX")
trap 'rm -rf "$tmp" "$out"' EXIT
mkdir -p "$tmp/api" "$tmp/web" "$tmp/kit"
cp -R "$backend/pom.xml" "$backend/.mvn" "$backend/mvnw" "$backend/src" "$tmp/api/"
(cd "$tmp/api" && ./mvnw -B -ntp -Drevision="$version" verify)
cp "$tmp/api/target/ai-agent-$version.jar" "$out/beauty-backend-$version.jar"
cp -R "$front"/{src,public,tests,package.json,package-lock.json,vite.config.js,index.html} "$tmp/web/"
(cd "$tmp/web" && npm ci --no-audit --no-fund && npm test && npm run build)
test -s "$tmp/web/dist/index.html"
export COPYFILE_DISABLE=1
tar --no-xattrs -czf "$out/beauty-web-$version.tgz" -C "$tmp/web/dist" .
# Package only the named deployment templates; runtime.env, private keys and server backups stay outside.
files=(README.md prepare.sh deploy.sh compose.yml runtime.env.example
       backend/Dockerfile backend/entrypoint.sh postgres/compose.yml postgres/install.sh
       rustfs/compose.yml rustfs/install.sh rustfs/bootstrap.sh rustfs/app-policy.json
       nginx/beauty.conf nginx/install.sh)
(cd "$kit" && tar --no-xattrs -cf - "${files[@]}") | tar -xf - -C "$tmp/kit"
tar --no-xattrs -czf "$out/beauty-deploy-$version.tgz" -C "$tmp/kit" .
(cd "$out" && shasum -a 256 "beauty-backend-$version.jar" "beauty-web-$version.tgz" "beauty-deploy-$version.tgz" > SHA256SUMS && shasum -a 256 -c SHA256SUMS)
mv "$out" "$dest"
echo "发布包已生成 $dest"
