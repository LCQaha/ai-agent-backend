# 妆研助手首次部署

适用于用户中心所在的 Ubuntu Docker 主机。站点为 `beauty.19271949.xyz`，共享网关管理目录为 `/opt/docker/nginx`。公网入口沿用 80/443。后端映射为 `127.0.0.1:8090 → 8080`，网关在 `app-net` 上直接转发到 `beauty-api:8080`。RustFS 在容器内监听 9000，PostgreSQL 在独立网络监听 5432。RustFS 控制台关闭。后台文件管理仍须通过项目的邮箱验证，问答接口允许匿名使用。

## 1. 准备站点和上传目录

在 DNS 中为 `beauty.19271949.xyz` 指向现有 HTTPS 网关。如果沿用 Cloudflare Origin CA，按现网站点开启代理并使用 Full (strict)。确认在用的证书覆盖新域名，以及 Nginx 容器挂载 `/srv/www`。归档内的证书、私钥和 `.env` 不需要传到服务器。

以下命令在服务器 root shell 执行。先建立上传目录，然后将本轮的 JAR、前端 tgz、部署工具 tgz 和 SHA256SUMS 四个文件传进去。每次上线使用独立版本号。

```bash
version=0.1.1
upload=/home/ubuntu/code/beauty/v$version
runtime=/opt/docker/beauty
kit=$runtime/kits/v$version
install -d -m 0755 -o ubuntu -g ubuntu "$upload"
```

上传完再执行。校验结果应有三个 OK。保留这个 shell 中的变量。

```bash
(cd "$upload" && sha256sum -c SHA256SUMS) &&
install -d -m 0755 "$kit" &&
tar --no-same-owner -xzf "$upload/beauty-deploy-$version.tgz" -C "$kit"
docker network inspect app-net >/dev/null
ss -lnt '( sport = :8090 )'
```

首次部署时宿主机 8090 应空闲；后续版本继续使用同一映射。Nginx 的新站配置已在 `$kit/nginx/beauty.conf`，在第 4 步校验后重载。其他站点仍由现有配置管理。

## 2. 准备凭据和运行设置

```bash
bash "$kit/prepare.sh"
test -e "$runtime/runtime.env" || install -m 0600 "$kit/runtime.env.example" "$runtime/runtime.env"
${EDITOR:-vi} "$runtime/runtime.env"
```

填写开发者 Gmail 地址 `MAIL_USERNAME`，发布配置会使用该地址登录 `smtp.gmail.com:587`、发信和接收管理验证码。使用其他 SMTP 服务时，可显式指定 `MAIL_HOST`、`MAIL_PORT`、`MAIL_FROM`、`KB_AUTH_EMAIL` 和宿主机密码文件 `BEAUTY_SMTP_KEY_FILE`。

填写 `OPENAI_MODEL` 和 `OPENAI_BASE_URL`。生产配置默认向聊天模型发送 `OPENAI_REASONING_EFFORT=medium`，换用其他模型时请填写该模型支持的强度。核对 embedding 模型、提供方及输出维数与计划使用的索引一致。若用独立的 embedding 服务，可配置 `OPENAI_EMBEDDING_BASE_URL`。若该服务还需要单独的密钥，在 `/opt/secrets/beauty/OPENAI_EMBEDDING_API_KEY` 放置仅本应用容器可读的文件，并创建 `/opt/docker/beauty/compose.override.yml`。发布脚本会一并加载，例如：

```yaml
services:
  backend:
    secrets:
      - OPENAI_EMBEDDING_API_KEY
secrets:
  OPENAI_EMBEDDING_API_KEY:
    file: /opt/secrets/beauty/OPENAI_EMBEDDING_API_KEY
```

后端以 UID/GID 10001 运行，所需凭据从宿主机单独挂载。以下命令在 root Bash 中录入模型 API Key 和开发者 Gmail 的 16 位应用专用密码，输入时隐藏字符。已有文件会沿用。启用 Google 两步验证后，在发件账号中生成应用专用密码。

```bash
(
  set -eu
  umask 077
  for name in OPENAI_API_KEY GMAIL_APP_PASSWORD; do
    file=/opt/secrets/beauty/$name
    if [[ -e "$file" ]]; then
      test -s "$file" || { echo "$file 为空，请核对"; exit 1; }
      continue
    fi
    read -rsp "请输入 $name：" value </dev/tty
    printf '\n'
    if [[ "$name" == GMAIL_APP_PASSWORD ]]; then
      value=${value//[[:space:]]/}
      [[ ${#value} -eq 16 ]] || { echo "应用专用密码应为 16 位"; exit 1; }
    fi
    test -n "$value"
    tmp=$(mktemp /opt/secrets/beauty/.credential.XXXXXXXX)
    trap 'rm -f "$tmp"' EXIT
    printf '%s' "$value" > "$tmp"
    chown root:10001 "$tmp"
    chmod 0440 "$tmp"
    ln "$tmp" "$file"
    rm -f "$tmp"
    trap - EXIT
  done
)
```

## 3. 安装存储

```bash
bash "$kit/rustfs/install.sh" &&
bash "$kit/postgres/install.sh"
```

RustFS 脚本建立持久卷 `ai-beauty-rustfs-data`、私有版本化桶 `ai-agent-kb`、独立应用账户和 `imports/` 范围内的对象策略。签名下载和上传通过新域名的 `/ai-agent-kb/imports/` 到达网关。PostgreSQL 17 使用持久卷 `beauty-pgdata`，安装 vector 扩展并创建普通应用角色 `kb_uploader`。两条安装命令均可重跑，已有密码应与宿主机密钥文件一致。仅在妆研助手专用卷或其成套恢复上使用。

## 4. 发布和验收

```bash
bash "$kit/deploy.sh" "$version" "$upload" &&
bash "$kit/nginx/install.sh"
curl -fsS http://127.0.0.1:8090/ai/kb/upload-auth/status
curl -fsS https://beauty.19271949.xyz/api/health
curl -fsSI https://beauty.19271949.xyz/
```

发布脚本使用已校验 JAR 在服务器构建 JRE 21 镜像，等待后端通过实际数据库查询，再把站点 `current` 原子切换到 `/srv/www/beauty.19271949.xyz/release/v<版本>`。站点安装脚本会检查运行中的 Nginx、核对首页内容并保留已有同名配置的备份。公网 curl 同时检验 DNS、边缘证书和源站连通性。

首次新建卷时知识库是空的。通过「数据库维护平台」验证邮箱，在保留目录层次的情况下上传知识库 Markdown，等文件索引变为“向量化完成”后，用包含该文件事实的问题测试问答，并验证下载原件。若要保留已有任务和对象版本 ID，需要一致性备份并成套恢复原 PostgreSQL 与 RustFS 数据；单独复制当前对象或只导入数据库会丢失版本关联。发布包不含本地语料、模型密钥、用户会话或数据库转储。

上线前再测一次真实流式响应（该操作会调用模型）。

```bash
curl -N -f https://beauty.19271949.xyz/api/ai/kb/ask/event-stream \
  -H 'Content-Type: application/json' --data '{"message":"你好"}'
```

应先收到 `turn.started`，随后收到多条 `answer.delta`，最后 `turn.finished` 为 `completed`。再用网页验证邮箱收码、上传、下载及两轮追问。第一次访问涉及真实 DNS、证书、SMTP 和模型账户，需在生产主机执行验收。

## 回滚

保留每一版上传目录、工具目录、镜像和 `/srv` 中的静态文件。需要退回时将版本号替换为以前已成功运行的版本，重新运行那一版的 `deploy.sh`；若站点规则也需要回滚，运行同一版的 `nginx/install.sh`。当前版本可读 `/opt/docker/beauty/active-version`。后端健康检查失败时脚本会尝试恢复上一个成功版本；首次发布没有旧版本。更新或回滚应用不删除数据卷。上线前对有数据的实例做 PostgreSQL 与 RustFS 的一致性备份；将来如有不兼容的数据库变更，需按相应版本的迁移计划处理。

## 本地重新打包

在源仓库使用 JDK 21、项目 Maven Wrapper 和前端 `.nvmrc` 对应的 Node 运行。输出目录须为新目录，默认读取同级 ai-agent-front 仓库。数据库集成用例由项目的 KB_*_TEST_JDBC_URL 变量启用，应指向独立的测试库。打包从指定的构建文件、源码和前端静态资产开始，包含工作区已保存的改动。

```bash
bash deploy/production/package.sh 0.1.1 /path/to/new-release/v0.1.1
```
