# 🚀 綦桐AI网关 Docker 版 — AI 开发代理自用指南

> ⚡ **本文件用途**：给 AI 开发代理（自己）看的操作手册。**只存操作方法、流程、踩坑教训，绝不存任何敏感信息**（token/密码/密钥/证书，一个都不写）。
> ⚡ **最高优先级**：每次迭代必须先读本文件再动手。违反流程 = 回滚重来。
> 🕳 **避坑字典**：历史全部错误/坑/血泪按分类整理在 **PITFALLS.md**（症状→根因→解法对照），编译/前端/部署/机器人/记忆等各类坑先查它！

---

## 0. 每次开发前的强制启动序列（缺一不可）

1. **🧠 查记忆**：`query_memory` 加载相关上下文（最近版本干了啥、有啥坑）
2. **📖 读本指南**：确认项目结构、版本号、部署方式没变
3. **💾 做备份**：`mkdir -p backup_YYYYMMDD_本次主题 && cp 要改的文件 $D/`
   - **★ v1.217 备份位置硬性规范：所有 .kt 备份一律放项目根目录 `backup/` 下，绝不能落在 `src/` 里！**（Gradle 会把 src 下所有 .kt 当源码编译，`备份_xxx.kt` 在 src 里 → 类重复声明 Redeclaration → 编译 FAILED。本次已踩坑）
   - 命令：`mkdir -p backup && cp src/xxx.kt backup/备份_$(date +%Y%m%d_%H%M%S)_模块名.kt`（同目录也可以，但 backup/ 是唯一合法位置）
   - 改哪个文件就备份哪个文件（榜样式：`cp xxx.kt backup_日期_主题/`）
   - **对照备份法（原版 APP 指南精髓）**：备份文件是「已知能编译通过」的参照物。改代码时**打开备份文件对照结构**（花括号/函数边界/缩进），照着备份逻辑改现有文件——这样不会出现花括号错乱、函数被吃
   - 7 天前的旧备份自动清理：`find . -maxdepth 1 -name 'backup_*' -mtime +7 -exec rm -rf {} +`
4. **✅ 核状态**：`git status -s` 确认工作区干净或知道自己改到哪
5. **🔢 升版本号**：**先升版本号，再改代码，再编译部署**（顺序不能反！）

> ⚠️ **v1.318.7 新增两条环境坑（每次编译/推送必看）**
> - **编译必须分离执行**：`gradle fatJar` 要 2.5~3 分钟，`code_runner` 与 `terminal` 都会超时卡死（terminal 卡死后连 `echo` 都不回）。正确姿势：写脚本用 `setsid nohup` 或 `subprocess.Popen(..., start_new_session=True)` 后台跑 → 日志重定向到 `/tmp/gb<ver>.log` → 末尾追加 `echo "EXIT=$?"` → 轮询日志里的 `EXIT=` 标记。
> - **本地 Git 服务（纯 git-sshd）必须指定 deploy key**：默认 `~/.ssh/id_ed25519` 对它无效（会 `Permission denied (publickey)`）。推送要用 `GIT_SSH_COMMAND="ssh -i /root/.ssh/qitong_app1_deploy -o StrictHostKeyChecking=no" git push gitea-docker master`。连通自检：`GIT_SSH_COMMAND=... git ls-remote gitea-docker refs/heads/master` 能返回 sha。
> - **`docker compose up -d` 不会因换 jar 而重启容器**（镜像 tag/compose 未变时判定「无需重建」）。换 jar 后必须 `docker compose restart`，否则 `version` 一直是旧的（本次实测：`up -d` 后仍是 1.318.6，`restart` 后才变 1.318.7）。
> - **`git archive HEAD | zip -q -X out.zip -` 会压出单条目 `-`**（526 个文件变成 1 个 7MB 的 `-`）。正确姿势：`git archive HEAD | tar -x -C /tmp/arc && cd /tmp/arc && zip -qr <绝对路径>.zip .`，打完用 `zipfile.namelist()` 核文件数。

> 📌 **从原版 DEV_GUIDE_v18 吸收的开发铁律（Docker 版适用部分）**
> 1. **改前先备份单个文件**（对照备份法）
> 2. **编译报错先恢复 .bak**，禁止 `git checkout`/`git restore`（会丢本地修改）
> 3. **改代码优先用工具编辑**（edit_file/python），避免手动替换格式错乱
> 4. **合并外部代码时先对比再合**：解压 → diff 共有文件 → 确认无冲突 → 只吸收我们缺的优化 → 编译验证（v44 教训：网友版无新功能，先 diff 再动）
> 5. **Git 提交前清理**：删 .bak、临时脚本、backup_*；git status 查敏感文件

---

## 1. 项目概览

| 项 | 值 |
|---|---|
| 工作区根路径 | `/data/user/0/com.ai.assistance.operit/files/workspace/docker-qitong-111` |
| 类型 | Kotlin(JVM) + Ktor 3.1 + SQLite，单 fatJar 跑 Docker |
| 源码位置 | `src/main/kotlin/com/qitong/gateway/` |
| 前端 | Kotlin 内联 HTML/JS（WebUi.kt 页面+CSS，AdminJs1~6.kt 前端逻辑） |
| 构建工具 | 系统 gradle（9.1.0，**工作区没有 gradlew**，用 `gradle` 命令） |
| 产物 | `build/libs/qitong-gateway-all.jar`（fatJar） |
| 端口 | 18080 Web 后台 / 18889 网关 API |
| 服务器 | <香港服务器>，部署目录 `<部署目录>/` |
| GitHub | qtgf520/Docker-qitong-ai-gateway（本地 remote 已嵌 token，直接 push） |
| 版本号格式 | `v1.N`（N 从 1 开始每次开发 +1，绝不重复；2026-10-06 起弃用旧 3.18.22-N，全部迁移为 1.N） |

---

## 2. 版本号规则（用户最在意，忘一次骂一次）

### 硬规则
- **每次功能改动/修复/文档调整，必须先升版本号再部署**。顺序：升号 → 改码 → 编译 → 验证 → 部署
- 当前基准版本见 `src/main/kotlin/com/qitong/gateway/model/Models.kt` 的 `val version`
- **版本号格式（2026-10-06 起强制）**：`1.N`（N 从 1 开始递增：1.1、1.2、…、1.99、1.100…）
  - 旧格式 `3.18.22-N` 已全部迁移为 `1.N`（3.18.22-1→1.1、3.18.22-2→1.2、…、3.18.22-99→1.99）
  - **3.18.22 前缀已彻底移除**，现在版本号就是 `1.N`（如 v1.99）
  - 以后每次升版本号：`1.99` → `1.100`（即 N 部分 +1）

- **🔴 版本号单一来源铁律（2026-12-05 v1.309 起强制，取代旧的「7 处同步」做法）**
  - **唯一改动点只有 2 个，且都必须改**：
    1. `model/Models.kt` → `object AppInfo { const val version }` ← **这是唯一真实来源**
    2. `build.gradle.kts` → `version`（**仅用于 jar 产物命名**，不对外显示）
  - 所有对外输出（`/api/status`、`/health`、前端 `APP_VER`、关于页、启动横幅）**全部引用 `AppInfo.version`**，不再有硬编码字面量。
    - `WebUi.kt` 的 `VER = "v" + AppInfo.version`，`APP_VER` 由它注入
    - 新增任何版本输出点时，**必须引用 `AppInfo.version`，禁止再写字面量**
  - **禁止再用 `sed 's/1.99/1.100/g'` 全局批量替换**。历史两次事故：
    - v1.218：全局替换把 `1.218` 误改成 `1.21`（洗串，README 标题被误伤）
    - v1.307：`Models.kt` 硬编码 `1.306` 没跟着 `build.gradle.kts` 升级，导致部署新 jar 后 `/api/status` 仍报旧版本，让人误判发布失败
  - **验证方法（每次发版必做）**：
    ```bash
    # 1) 确认代码里只有这两处定义
    grep -rn 'version' build.gradle.kts src/main/kotlin/com/qitong/gateway/model/Models.kt
    # 2) 确认没有别的硬编码字面量（应无输出）
    grep -rn '"1\.[0-9]\{2,3\}"' --include=*.kt src | grep -v 'Triple(' | grep -v 'AppInfo'
    # 3) 部署后实地核对远端真实返回值
    curl -s localhost:18080/api/status | grep -o '"version":"[^"]*"'
    ```
  - **v1.128 这类「系统检测到旧版本号」的正确判断方式**：先跑上面第 2 条 grep。
    如果命中的全是 `Triple("v1.xxx", ...)` 更新日志条目或 `// ★ v1.xxx` 历史注释，那是**正常的历史记录，不是版本不一致**，不要动它。

- **🔴 发版闭环铁律：版本号必须与 Git 对象对齐（2026-12-05 事故后新增）**
  - **现象**：v1.303~v1.306 四个版本编译部署了 jar、线上也在跑，但 **Git 里完全没有这些 commit 和 tag**（`git log --all` 直接跳到 v1.302 → v1.307），`Database.kt` 和 `README.md` 的更新日志也漏了这 4 条。
  - **后果**：用户看不到更新说明；事后无法从 Git 还原这几个版本做了什么；只能靠代码里的 `v1.303b/c/d` 注释反推。
  - **铁律**：**发版必须当轮走完 commit → tag → push → Release → 更新日志，一个都不能攒到下一版**。
    只要 `build.gradle.kts` 的 `version` 变了，就必须有对应的 commit + tag + Release + README/Database 条目。
  - **自检命令**（发版后跑，确认没有版本号孤岛）：
    ```bash
    # 列出所有 tag，与 Model.kt 的版本对照，看有没有跳号
    git tag | grep -E '^v1\.' | sort -V | tail -15
    # 确认每个版本在更新日志里都有条目
    grep -c '^### v1\.' README.md
    ```

- CHANGELOG 条目格式：`### v1.N（日期）· 一句话主题` + 每条改动一行 `- xxx`
- **更新日志三处同步（每次发版必做，用户靠「关于网关」页看更新了啥）**：
  1. `README.md` CHANGELOG 顶部插新条目（最新在上，旧在下）
  2. `db/Database.kt` 的 `seedUpdateLogsIfEmpty()` 列表最上方加同名条目（v1.100 起每次启动自动补齐/更新，与 README 一致）
  3. GitHub Release body 写同一版本说明
  - ⚠️ **禁止只改一处**：README/关于页/Release 三处必须全同步，用户三个入口看到的一致
  - ⚠️ **禁止漏版**：中间版本哪怕只是小修，也必须有条目。发版前先核对「上一个有日志的版本 → 当前版本」之间有没有缺号。
- **发布版规则（每次发版必做，用户靠它收更新通知）**：
  1. 部署验证通过后先推代码：`git push origin master`
  2. 打 tag 推送：`git tag v1.N` + `git push origin v1.N`
  3. **同步创建 GitHub Release**（API 自动建，无需附文件）：POST https://api.github.com/repos/qtgf520/Docker-qitong-ai-gateway/releases
     ```json
     {"tag_name":"v1.N","name":"v1.N","body":"綦桐AI网关 Docker 版 v1.N\n\n<版本一句话说明>","draft":false,"prerelease":false}
     ```
     认证：`Authorization: Bearer <remote中的token>`（remote URL 里 `用户名:token@`，取冒号后到 @ 前的部分）
     ⚠️ tag 统一带 `v` 前缀（v1.N），不要建无前缀的 `1.N`（踩过坑：无前缀会重复+难管理）
   4. 这样 GitHub Releases 页会全版本可见，Watch 用户收到更新通知
   - ⚠️ **中转 push 禁用 `git push --mirror`**（v1.272 踩坑：本地直连 TLS 失败后改服务器 bundle 中转，`--mirror` 以 bundle 为准强制同步，bundle 只含当前版本对象 → 远端 267 个历史 tag 被全部删除）。正确做法：
     - 只恢复正常推送：`git push origin master` + `git push origin v1.N`（增量，不删别的）
     - 若必须用 bundle 中转，bundle 必须 `git bundle create x.bundle --all`（含全部分支与 tag），push 前先 `git bundle verify` 确认「records a complete history」
     - 误删后的恢复：完整 bundle `git clone --bare` 成临时仓 → `git push --mirror` 用它（此时含全部对象才能安全 mirror）→ 完事 `rm -rf` 临时仓
   - ⚠️ **Release API 认证用 python3 urllib 遍历 .git-credentials 多条凭据逐条试**（v1.272 踩坑：`sed` 从多行凭据提取会把 token 截断导致 401 Bad credentials；服务器上有多条 github.com 凭据，取能用的那条）

---

## 3. 开发修改流程（对照备份法）

1. 先 `grep`/`grep_context` 定位相关代码，**理解上下文再动手**（禁止盲改）
2. 备份要改的文件
3. 改动尽量用 `edit_file` 工具；但**涉及多行删除/复杂转义时，用 python/sed 比 edit_file 稳**
4. **多段行号删除的坑**：必须**从后往前删**（先删行号大的段），正序删除会因行号漂移误删相邻代码！
   ```python
   # 正确姿势：从后往前
   for (start,end) in [(大段),(中段),(小段)]:
       del lines[start-1:end]
   ```
5. 删代码前用 `grep -n` 确认边界行内容，删后立即 `read_file_part` 验证上下文没被切断
6. 删错就从 `.bak`/backup 恢复：`cp backup_xxx/文件.kt 文件.kt`（**禁止 git checkout 恢复，会丢本地其他修改**）

---

## 4. 编译

```bash
cd /data/user/0/com.ai.assistance.operit/files/workspace/docker-qitong-111
gradle fatJar --rerun-tasks   # ★ 必须 --rerun-tasks！
```

### 血泪教训
- **`--rerun-tasks` 必加**：不加的话 gradle 缓存会导致 AdminJs/WebUi 前端改动**不进 jar**，线上还是旧 UI，用户会炸
- 编译成功标志：`BUILD SUCCESSFUL`
- 产物：`build/libs/qitong-gateway-all.jar`
- 编译前确认 `version` 已升、无 `git status` 未提交的临时测试文件

---

## 5. 部署（Docker 服务器）

### 流程（本地构建 → scp 传 jar → 服务器换 jar → 重建容器）

**① 本地 scp 上传 jar**（用 <部署私钥> 私钥，免密）：
```bash
cd 工作区
JAR=$(ls build/libs/qitong-gateway-*-all.jar | head -1)
scp -i /root/.ssh/<部署私钥> -o StrictHostKeyChecking=no -o ConnectTimeout=10 \
  "$JAR" root@<香港服务器>:<部署目录>/qitong-gateway.jar.new
```
**★ gzip 管道备用方案（scp 大文件被 Connection closed 时用）：**
```bash
gzip -c "$JAR" | ssh -i /root/.ssh/<部署私钥> -o StrictHostKeyChecking=no root@<香港服务器> 'cat > <部署目录>/g.gz && cd <部署目录> && gunzip -f g.gz && mv g qitong-gateway.jar.new'
```

**② 服务器换 jar + 重建容器 + 存储治理（★ 每次部署必做，防止存储爆满锁机）**：
```bash
cd <部署目录>
# ★ 部署前检查磁盘（存储治理铁律 Step0）：可用 < 5G 立即全量清理再继续，否则锁机风险
df -h / | tail -1
cp qitong-gateway.jar qitong-gateway.jar.bak_v旧版_$(date +%Y%m%d_%H%M%S)
mv qitong-gateway.jar.new qitong-gateway.jar
docker compose up -d --build    # ★ 必须 --build，否则不 COPY 新 jar！
# ========== ★ v1.175 存储治理铁律（每次部署后必清，防磁盘爆满锁机） ==========
# 1) 旧 jar 备份只留最新 1 个
ls -t qitong-gateway.jar.bak_* 2>/dev/null | tail -n +2 | xargs -r rm -f
# 2) 旧 tgz 备份只留最新 1 个
ls -t qitong-backup-*.tgz 2>/dev/null | tail -n +2 | xargs -r rm -f
# 3) Docker 悬空镜像/构建缓存/无用网络卷（大头）
docker image prune -af 2>/dev/null
docker builder prune -af 2>/dev/null
docker system prune -af --volumes 2>/dev/null
# 4) 容器日志截断（journald/docker logs 常被忽略的隐藏大头，爆满元凶之一）
truncate -s 0 $(docker inspect --format='{{.LogPath}}' qitong-ai-gateway 2>/dev/null) 2>/dev/null || true
journalctl --vacuum-size=50M 2>/dev/null
# 5) /tmp 临时文件（bundle/zip/脚本）
rm -f /tmp/*.bundle /tmp/*.zip /tmp/*.sh /tmp/qitong-* /tmp/g.gz 2>/dev/null
# 6) 容器内 apt 缓存 + 构建残留
docker exec qitong-ai-gateway sh -c 'rm -rf /var/lib/apt/lists/* /tmp/* 2>/dev/null' 2>/dev/null || true
# 7) ★ 部署后复核磁盘：可用空间应明显回升；< 5G 再次告警
df -h / | tail -1
```
> ⚠️ **v1.175 血泪教训（存储爆满锁机）**：本次因旧包/镜像/日志/临时文件堆积，服务器存储 100% 爆满直接锁机（SSH/HTTP 全部不可达，非网络限流！），用户被迫处理。**每次部署必须执行上面 7 步全部清理**，部署前检查磁盘、部署后复核两条硬门禁不可跳过。JVM 已限堆（-Xmx512m）+ 容器 mem_limit 1280m + 存储清理 7 步，双管齐下杜绝爆满。
> ⚠️ **v1.164 血泪教训（内存爆满）**：旧 jar 备份 5 个 + tgz 10 个 + 未使用镜像，曾堆到 818M。部署后立即清理（只留最新）。

### 血泪教训
- **`docker compose up -d --force-recreate` 不会重新 COPY jar**！必须 `--build`（或 `update --force` + `up -d --build`）
- 服务器 `<部署目录>/` 是源码+jar 混合目录，但**服务器无 git 仓库、无 gradle**，只能靠换 jar 部署，别在服务器上拉代码构建
- 部署后等 10~15 秒（容器启动+健康检查），再验证 /health
- **v1.141+ 血泪坑：服务器 sshd 会间歇性握手限流**（22 端口 open 但 ssh 卡在 connect，主服务 HTTP 一直正常）。频繁重试会加重限流。对策：①等 60~180s 自动恢复；②加大 ConnectTimeout；③别用循环狂试；④部署脚本优先 gzip 管道（比 scp 抗抖动）
- **v1.141+ 血泪坑：服务器 sshd 会间歇性握手限流**（22 端口 open 但 ssh 卡在 connect，主服务 HTTP 一直正常）。频繁重试会加重限流。对策：①等 60~180s 自动恢复；②加大 ConnectTimeout；③别用循环狂试；④部署脚本优先 gzip 管道（比 scp 抗抖动）

---

## 6. 验证（告诉用户"好了"之前必须做）

### ① 后端接口验证（服务器上）
```bash
curl -s http://localhost:18889/health
# 期望 {"status":"ok","version":"N",...}
curl -s http://localhost:18080/ | grep -o 'N' | head -1
docker ps --filter name=qitong-ai-gateway --format '{{.Status}}'   # 要 (healthy)
```

### ② 前端 UI 验证（★ 静态 HTML 检查，不用登录！）
```bash
# admin 页面是内联 JS，直接抓下来 grep 关键字符串即可验证前端改动是否进 jar
curl -s -m 30 http://<香港服务器>:18080/admin -o /tmp/check.html
grep -o 'N' /tmp/check.html | head -1          # 版本号
grep -c '要删除的类名' /tmp/check.html                  # 应为 0（清理验证）
grep -c '要新增的类名' /tmp/check.html                  # 应 >0（新增验证）
grep -c 'data-page="skills"' /tmp/check.html           # 菜单入口应 =1
```

### ③ 血泪教训
- **❌ 禁止反复用登录接口试密码/跑 token 验证**（会触发登录失败告警，用户骂"你在乱跑token"）
- ✅ 前端验证一律走**静态 HTML grep**，又快又安全
- playwright 可用但浏览器二进制在 `/root/.cache/ms-playwright/chromium-1228/chrome-linux/chrome`，登录选择器是 `#lgUser/#lgPass/.btn[onclick="doLogin()"]`

---

## 7. Git 操作

```bash
cd 工作区
# 提交前清理测试脚本 + 备份
rm -f qt_*.js                    # 临时 playwright 脚本
find . -name '*.bak' -delete     # 单文件备份
git status -s                    # 确认无敏感文件（jks/token/apk）
# 提交（本地）
git add -A
git -c user.name='qtgf520' -c user.email='qtgf520@github.com' commit -m 'feat/fix(分类): 说明'
# 推送 GitHub（remote 已嵌 token，直接推）
git push origin master
```

- 提交信息规范：`feat(ui): ...` / `fix(settings): ...` / `docs: ...`
- 推送成功标志：`e95f416..09f51f2 master -> master`
- ⚠️ 敏感文件（*.jks/*.keystore/*.idsig/*.apk/*.aab）**禁止 commit**，提交前 git status 检查

### bundle 中转（备用，一般不用）
本地无外网直推时：`git bundle create /tmp/b.bundle --all` → scp 到服务器 `/tmp/` → 服务器 `git clone /tmp/b.bundle /tmp/qitong-git` → 但服务器**没有 GitHub token**，所以**直接用本地 git push 更省事**。

### 7.1 本地自建 Gitea（内网开发协作仓库，与工程师协作专用）

> **仓库分工（2026-12-04 修正，别搞错）**
> - **Docker 服务器版** → `qitong-Docker-1/qitong-Docker-xs`（本项目，remote 名 `gitea-docker`）
> - **Android APP 版** → `qitong-Docker-1/qitong-app-1`（remote 名 `gitea-app`）


**⚠️ 铁律（用户 2026-12-03 明确）：本地 Gitea 与线上仓库严格隔离**

| 仓库 | 定位 | 敏感信息 |
|---|---|---|
| **本地 Gitea**（地址见 `DEV_GUIDE.local.md`）| 内网开发协作、和工程师一起开发 | **可以放任何密码、密钥、重要文件、.bashrc、db 配置、私钥等**，不脱敏 |
| **线上 GitHub / GitCode** | 公开发布区 | **严禁任何敏感信息**（token/jks/密码/内网 IP/账号），只放脱敏代码 |

- 同一份代码可同时推两边，但**推线上前必须过一遍脱敏检查**（git status + grep token/password）。
- 本地 Gitea 泄露代价低（内网 VPN 内），线上泄露代价极高（公开可搜）。

**连接配置（已完成，直接用）**
```bash
# 仓库地址（SSH 端口见 local，公网 22 不通）
# <地址见 DEV_GUIDE.local.md>
# 私钥：/root/.ssh/<见 local>

cd 工作区 && bash push_to_gitea.sh     # 一键推本地 Gitea（master+internal）
```

- remote 名：`qitong`；默认分支：`master`
- 推送成功标志：`* [new branch] master -> master` 或 `xxx..yyy master -> master`
- 私钥放 `/root/.ssh/`（工作区外），`.gitignore` 已屏蔽 `.deploy_key*`
- ⚠️ **内网 IP / 具体端口 / 私钥路径 / 跳板信息全部写在 `DEV_GUIDE.local.md`（已 gitignore，不进任何远程）**，本文档保持脱敏可安全推线上

---

## 8. 踩坑记录（血泪教训汇总，必须反复看）

| # | 坑 | 后果 | 正确做法 |
|---|---|---|---|
| 1 | **版本号忘了升** | 用户发现线上没变，狂骂 | 先升号再部署，7 处全同步 |
| 2 | **gradle 不加 --rerun-tasks** | 前端改动没进 jar，线上旧 UI | fatJar 必加 --rerun-tasks |
| 3 | **docker compose 只 up -d --force-recreate** | 不 COPY 新 jar，白部署 | 必须 `--build` |
| 4 | **python 正序删多段** | 行号漂移误删相邻代码 | 从后往前删，删后验证上下文 |
| 5 | **反复登录试密码验证 UI** | 触发登录失败告警+乱跑 token | 静态 HTML grep 验证 |
| 6 | **JSON.stringify 裸引号传对象** | onclick 属性提前闭合，弹窗打不开 | 传 ID，函数内重新拉取；引号用 " |
| 7 | **edit_file 与终端转义不一致** | 替换"没变化"或误转义 | 复杂改动用 python/sed 文件级操作 |
| 8 | **heredoc 在 terminal 里被 bash 吃掉** | node -e 等带引号脚本报 syntax error | 写成 .js 文件再 node 执行 |
| 9 | **QQ 机器人 Token 鉴权** | 官方 2026-07 已废弃 token，登录不上 | AppID+AppSecret 换 AccessToken |
| 10 | **强制故障池已在池中不移位** | 点灯无效"啥也没变" | 无条件 remove+add(0) 置首位 |
| 11 | **聊天页做成后台侧边栏样式** | 用户要的是聊天页本身全屏 | 左会话列表+右消息区+顶部菜单 |
| 12 | **删了侧边栏"技能"菜单入口** | 用户说的是管理页内容不是菜单，狂骂 | 管理页内容可删，**菜单入口绝不删** |
| 13 | **QQ"创建终端"被 AI 当闲聊** | 返回创建成功但终端里没有 | 关键词硬编码接入 TerminalManager |
| 14 | **浏览器缓存看不到新 UI** | 用户报"线上没有"实际是缓存 | 让用户 Ctrl+F5 强刷 |
| 15 | **服务器 /tmp/qitong-v17-clone 会消失** | 服务器重启后临时目录没了 | 不依赖服务器临时 git，直接本地 push |
| 16 | **全局 volatile 变量存请求上下文** | 万人并发流式响应期间 label 被其他请求覆盖→按密钥统计串号/不同步 | 请求上下文（apiKeyLabel 等）必须参数传递，禁止全局变量 |
| 17 | **记忆只对绑定账号用户生效** | 微信未绑定用户"没记忆"（QQ 有微信没有） | 未绑定用户按 openid 走独立记忆通道（tags=wx:{openid}，对齐 QQ） |
| 18 | **扣费金额 toFixed(2) 显示** | 小额扣费（<¥0.005）显示成 ¥0.00→用户以为扣费没记录 | 金额 <0.005 用 toFixed(4) 动态精度显示 |
| 19 | **群聊只有成员级上下文无群级记忆** | 群话题记不住、跨天群聊丢上下文 | 加群级公共记忆（tags=group:{groupOpenid}，注入+沉淀+管理接口） |
| 20 | **机器人停止/新消息被串行锁堵住** | 用户发停止要等旧任务跑完才响应；发新消息被旧任务排队堵住 | 每用户维护 activeCalls（OkHttp Call 可 cancel）+ userJobs（协程 Job 可 cancel）；停止=立即 cancel，新消息=取消旧任务立即接上下文继续干 |
| 21 | **OKHttp 是同步阻塞 API** | askModel 里 execute() 阻塞线程，不能直接抛 CancellationException 中断 | 用 activeCalls[user]?.cancel() 记录并取消正在执行的 Call，模型调用处注册/注销 |
| 22 | **Agent 循环轮数太少（5-8轮）** | 复杂多步任务干不完就停，用户以为"卡了" | 轮数提到 20；单轮模型等待 90s（长思考）；长任务每 30s 推一次进度提示 |
| 23 | **沙盒函数权限表与 KNOWN_FNS 不一致** | 模型调用函数名对不上→功能静默失败 | 加函数必须三处同步：KNOWN_FNS + 权限表 + KNOWLEDGE_JSON + when(fn) 实现 |
| 24 | **页面重划删除卡片后残留 JS 回调** | 等异步回调操作已删 DOM 元素→空指针/白屏 | 删除页面卡片时同步删其渲染回调，或回调用 if(el) 判空 |
| 25 | **heredoc 在 terminal 里引号出错** | python <<'PY' 含双引号嵌套报 syntax error | 复杂脚本用 create_file 写 .py 文件再执行，别用 heredoc 硬塞 |
| 26 | **GitHub API 建 Release 401 Bad credentials** | remote URL 是 `qtgf520:token@` 格式，正则把用户名+token 一起当 token | 解析 remote 用 `https://(?:[^:]+:)?([^@]+)@github` 只取冒号后 token |
| 27 | **版本号漏改 build.gradle.kts** | 只改 Main/Models/WebUi 的版本，jar 文件名还是旧版 | 发版前 grep 全部版本位置：Main.kt(3处)+Models.kt+WebUi VER+build.gradle.kts version |
| 28 | **聊天页 CSS 全屏贴合** | 只改 .chat-layout 高度不够，父容器 .content 有 padding/卡片留白 | `.content:has(#chatLayout){padding:0!important}` + `#view-chat .chat-layout{height:calc(100dvh-52px)}`；移动端减底部导航 116px |
| 29 | **前端序列化 data class 输出 toString** | content_blocks 返回 `ContentBlock(...)` 而非 JSON，前端拿不到结构 | encodeElement 不认识自定义 data class；必须提供 toMap() 递归转换后再塞进 Map/List |
| 30 | **注释残留外部项目名** | 从别处借鉴/迁移代码后注释留着来源名，被用户抓到骂 | 借鉴代码落地后全局 grep 已知来源名清单（外部开源项目名）清零，统一改自研描述 |
| 31 | **内网 git push 要密码** | gitdev 仓库用 GIT_SSH_COMMAND 不带密码会卡在 password 提示 | `SSHPASS=<内网git密码> GIT_SSH_COMMAND='sshpass -e ssh -o StrictHostKeyChecking=no' git push ...` |
| 32 | **onclick 多层引号嵌套炸 SyntaxError** | 复制按钮 onclick 里 JSON.stringify+unescapeHtml 引号地狱，node --check 直接报错 | 全局存储 `_msgCopyStore.push(content)` + onclick 只传索引 `copyChatMsg(i)` |
| 33 | **Markdown 任务清单被无序列表吞** | `- [x]` 被 md-ul 正则先匹配吃掉，任务清单渲染为 0 | 任务清单正则在无序/有序列表**之前**处理 |
| 34 | **失败补丁脚本被 git add 误提交** | 补丁脚本 assert 失败但文件还在工作区，git add -A 全带上 | 每次 git add 前 rm -f qt_*.py 临时脚本；误提交用 git rm --cached + commit --amend 修正 |
| 35 | **opencode 接网关要 env 变量方式传 key** | 配置里写死 key 会进工作区/泄露 | provider options.apiKey 用 `{env:QITONG_GATEWAY_KEY}`，运行时 export；配置 json 只留占位 |
| 36 | **本地库迁移正式服务商** | 本地空库没模型，qtai-sj 返回 No available model（链路通但无模型） | 从正式库导出 providers+models 为 JSON，本地按 id 映射重插（6服务商+159模型一次过） |
| 37 | **Kotlin private 类被 public 函数暴露** | 加限流统计时 public fun 参数用了 private class Bucket → 编译报 exposes its private-in-class parameter type | 内部辅助函数（recordRpm/recordTpm/rpmInWindow等）全部 private，仅留对外入口 public（如 recordTokens(String)） |
| 38 | **页面去重要查干净残留** | 删了独立「系统监控」页后 loaders.monitor/view-monitor/data-page 残留导致切页报错 | 删菜单+视图+loader 三件套后用 grep 复查 `loaders.monitor|view-monitor|data-page="monitor"` 应为 0 |
| 39 | **流式 readTimeout(0)=无限等待卡死** | 上游挂起不吐数据客户端无限等，故障转移也救不回→用户卡顿/卡断 | 流式客户端 readTimeout 300s 兜底 + 每次上游尝试 withTimeoutOrNull 320s 判失败切下一模型 |
| 40 | **微信长轮询首轮成功不置 ONLINE** | `if (backoffMs > 2000L)` 才置 ONLINE，首次启动永远"启动中" | 长轮询无异常返回即置 ONLINE（去掉 backoffMs 条件） |
| 41 | **sanitizeRequestBody 拼接坏 JSON** | 想加 safety 剥离时 bodyStr2+sb 两个 JSON 拼接→坏 JSON | 直接对同一 sb 变量做所有替换，返回单个完整 JSON |
| 42 | **内网 git 仓库路径是 /home/gitdev/** | 误以为 gitdev 仓库在 /home/git/，ls-remote 报 not a repository（gitdev 是纯 git 账号不能执行 shell） | 正确路径 `ssh://gitdev@qitong.pve.jili5.cn:6062/home/gitdev/docker-qitong-111.git`；探测用 for 循环 ls-remote 对比 HEAD |
| 43 | **DEV_GUIDE 存真实密码被开源包带出** | 踩坑 31 样例写了内网 git 密码明文，git archive 打开源包把密码带出去，红线违规 | DEV_GUIDE 任何样例只写 `<内网git密码>` 占位不写真值；发版前 grep 全包敏感词（内网git密码 / 服务器密码 / 证书口令 / github令牌 模式）清零 |
| 44 | **Kotlin 块注释里写 `/*` 触发嵌套注释未闭合** | detectModality 注释写 `(/v1/images/*)` 里的 `/*` 开启内层注释 → 编译器报 Missing '}' + Unclosed comment，连带后续所有代码错位（大量 Unresolved reference 看似其他文件坏了，v1.161 排查 40+ 分钟） | Kotlin 块注释支持嵌套，注释内严禁出现 `/*` 组合（路径描述改写成 `images接口` 等）；改注释后编译报奇怪的 Missing '}' 先 grep 注释里的 `/*` |
| 45 | **服务器内存越积越满（旧包不清）** | 每次部署留旧 jar 备份 + 旧 tgz + 未使用镜像，曾堆到 818M 且 swap 611M，用户炸「内存不能每次开发爆满」；Java 默认堆 = 物理内存 1/4 无上限 | Dockerfile 显式限堆 `-Xmx512m` + compose `mem_limit: 1280m`；部署后自动清理（jar 只留最新1 + tgz 只留最新1 + docker image prune）——规则写进 DEV_GUIDE 部署章节必做（v1.164 实测容器内存 337M→164M，系统可用内存 +500M；v1.318.10 复核：1024m 真稳态 852MiB=83% 偏紧，1280m 真稳态 820MiB=64% 达标） |
| 46 | **QQ 机器人记忆不如微信** | QQ 绑定用户仍走 qq:{openid} 简单记忆，微信已走账号记忆（getMemories 带日期标记+滚动摘要），两通道不同源 | QQ 绑定账号后优先走 getMemories(effUserId)+getMemorySummaries，未绑定才回退 qq:{openid}；让 QQ/微信/内置聊天记忆同源（v1.164） |
| 47 | **Database.query/queryOne/stmt 是 private，跨类调用编译 13 错** | 给 QQ/微信加关键词记忆检索时直接 `db.query(...)`，Kotlin 编译拦截 private 访问，连带 isNotEmpty/forEach 一片报错 | 在 Database 类内加 public 包装方法（如 searchQqBrainMemories/searchWxBrainMemories），外部只调 public；编译报 private 访问先查 Database（v1.230） |
| 48 | **JsonPrimitive 没有 isBoolean，布尔解析要用 content** | v1.230 写 `isBoolean` 编译报 Unresolved reference；v1.231 只认 isString 导致 JSON 布尔 true 被吞成 false，测速自动启停"开了等于没开" | 统一 `JsonPrimitive.content` 字符串判断：布尔 true 的 content="true"、字符串 "true" 同、数字 1 是 "1"，一个 content 通吃；凡是"开关开了没反应"先怀疑后端布尔解析（v1.231 核心根因） |
| 49 | **autoEnable 没机会启用停用模型** | getSpeedTestModels 用 getEnabledModels() 只列已启用模型，停用模型不进测速队列；speedTestOneModel 对停用模型短路不真测 | "自动启用"类功能把停用模型也列入测速队列（getModels() 全量），测速只要求服务商启用就真测（v1.231） |
| 50 | **测速「通道数」按能力声明虚算** | 公式 `1 + (vision?1:0) + …` 下文本测速失败也算 1 通道、全失败仍显示「N通道」，用户看不出能不能用；getSpeedTestModels 也按能力算，刷新后数据是假的 | 通道数只统计**真实测通**的通道；`ModelHealth` 加 `channelCount` 由 speedTestOneModel 实测写入，getSpeedTestModels 读 `h.channelCount`；自动启停也一律走「任一通道通」判定（v1.270） |
| 51 | **git diff / grep 输出被 less 分页器接管卡死终端** | `git diff`、长 `grep -n` 结果进 less，后续所有命令阻塞超时（连 echo 都不返回） | 统一加 `\| cat` 或 `git --no-pager`；已卡住时发 `q` 再 `Ctrl+C` 退出，不要循环重试 |
| 52 | **批量删测试数据误杀真实用户数据（v1.297 严重事故）** | 清理自测 API key 时用 `delete from api_keys where key like 'sk-qt-%'`，把系统自动生成的用户 key（同前缀）24 条真实生产 key 一并删除，14+ 用户瞬间无法调用 | **铁律：禁止用 LIKE 模糊条件删业务数据表**。清理测试数据必须枚举精确 key 白名单（如 `key in ('sk-qt-reg1.297',...)`）；删除前先 `select` 打印将删记录人工核对条数与 label；批量删除前必须先 `cp gateway.db` 快照。误删恢复路径：服务器 `data/gateway.db.bak_v1285_*` 等历史备份按主键 `insert or replace` 补回（表结构须先比对一致） |
| 53 | **SSE 响应漏 `data: ` 前缀客户端显示空白** | 额度耗尽提示的流式分支直接 write 裸 JSON，客户端按 SSE 协议解析不到内容 → 用户看到空白 | 任何 SSE 下发必须 `writeFully(("data: " + json + "\n\n").toByteArray())`，结尾补 `data: [DONE]`；改流式响应后务必用真实 stream:true 请求验证解析出的文本非空 |
| 54 | **数值 0 被当「未配置」导致无法关闭功能** | 免费额度 `quota_limit=0` 被 `if (limit > 0) ... else 默认值` 回填成 10 万，管理员想彻底关闭免费额度做不到 | 「值可合法为 0」的配置必须用独立 `inited` 标记区分「从未初始化」与「显式设为 0」，不能靠 `>0` 判断；写入侧同步打 inited 标记 |
| 55 | **点灯把模型置顶顶掉池首（v1.299）** | 用户语义「点灯=立即切到这个模型，但池顺序不变」，原实现 `list.remove+add(0)` 放到池首，导致故障转移第一优先被篡改 | 已在池内：只写 `active_model_key`，顺序零改动；不在池内：`list.add(modelKey)` 追加尾部。**任何"切换"类操作都不得隐式改池顺序** |
| 56 | **新页面渲染完成后仍显示「加载中」，误判为 JS 坏** | v1.299 调度大脑卡片快照里显示"加载中..."，实际 `sdBody.innerHTML` 已有 53K 字符——是**旧页面实例的缓存快照** | 排查"渲染没出来"先取 `document.getElementById(x).innerHTML.length` 看真实 DOM，别只信 snapshot 文本；比较长度>0 即已渲染，再强制硬刷新确认 |
| 57 | **大模型决策类集成必须带「候选白名单校验 + 超时 + 缓存 + 兜底」四件套** | SmartDispatcher 若直接采信大脑返回的任意 key，大脑幻觉一个不存在的模型会导致请求彻底失败 | ①返回 key 必须 `in candidates` 才采用；②`withTimeoutOrNull(14s)`；③结果缓存 20s 省 token；④任何异常/超时返回 null 走原有排序。**接入 LLM 决策的功能一律按此四件套实现** |

---

## 9. 结构速查

| 文件/目录 | 职责 |
|---|---|
| `WebUi.kt` | 登录页/后台 HTML + **全部 CSS**（聊天全屏样式在这） |
| `AdminJs1.kt` | 核心框架 + 首页 + 服务商 |
| `AdminJs2.kt` | 聊天页前端（会话/消息/标题/模型下拉） |
| `AdminJs3.kt` | 设置页 + 记忆 + 用户管理 |
| `AdminJs4.kt` | 主题切换 |
| `AdminJs5.kt` | QQ 机器人页 |
| `AdminJs6.kt` | 技能库 / 工作流 / MCP 管理 |
| `Main.kt` | 全部路由 + 认证 + 版本号 |
| `http/AdminApi.kt` | 输入校验 + 响应封装 |
| `http/SkillExecutor.kt` | 技能执行（600001 查状态等） |
| `http/TerminalManager.kt` | Web 终端会话（临时） |
| `db/Database.kt` | SQLite 全部表 + CRUD |
| `qq/QqBotManager.kt` | QQ 机器人网关/插件/提醒/游戏 |
| `model/Models.kt` | 配置项 + **版本号** |

---

## 10. 设计原则（UI 偏好，用户原话归纳）

- 主色靛蓝 `#4F46E5`、青 `#06B6D4`、深底 `#0F172A`、卡片 `#1E293B`
- 聊天页参考**全屏聊天应用**：左侧会话列表（带头像）+ 右侧消息区 + 顶部模型/菜单，输入框固定底部
- 管理页内容与菜单入口是两回事：**内容可清理，菜单入口保留**
- 邀请只留个人中心、技能只留独立页（但侧边栏菜单都保留）
- 所有页面数据按当前登录用户隔离（统计/排行榜/密钥/记忆）
- API 出错返回 OpenAI 风格错误体，不要 500
- 测速后台持续跑带进度条，离开页面不中断

---

## 11. v1.217 变更记录（2026-11-13）

- 插件市场在线拉取真实现：marketPull(url, install) 位于 PluginManager.kt 152-203 行，支持 {plugins:[...]} 与顶层数组两种索引格式，比对本地版本输出 新增/升级/已装 状态；install=true 时走 installFromEntry 下载 zip、解压、校验 plugin.json、失败 deleteRecursively 回滚、成功后 scanAll 热重载；sanitizeName 正则过滤防路径穿越。依赖用项目已有 okhttp3 与 java.util.zip，无新增三方包。
- 插件市场路由：Main.kt POST /api/plugins/market，admin 鉴权，透传 install 布尔。
- 插件运行时隔离：新增 @Volatile pluginTimeoutMs=5000L 与守护线程池 pluginExecutor（线程名 plugin-exec，daemon）；invokePluginAction 改用 fut.get(timeout)，超时时 fut.cancel(true) 真中断，ExecutionException 上抛 cause；onMessage 用 runCatching 包裹，单插件失败打印 插件id/异常类/耗时/原因 后 continue，不再拖垮整轮消息分发。
- 版本号：Models.kt、build.gradle.kts、WebUi.kt 均升到 1.217。

## 12. v1.218 变更记录（2026-11-13）

- 插件市场前端入口：AdminJs10.kt 插件管理页 action-bar 新增「🏪 插件市场」按钮，openPluginMarket() 用 prompt 填索引地址（install:false 预览）→ renderMarketList() 按行展示 🆕/⬆️/✅ 状态、可装项给「安装」按钮 → installFromMarket(url,name) 调 install:true 安装后 toast+刷新列表；默认地址为占位预填不发起请求；仅改 AdminJs10.kt。
- 备份位置硬性规范（踩坑自填）：所有 .kt 备份一律放项目根 backup/，严禁落 src/（Gradle 把 src 下 .kt 当源码 → 备份文件导致类重复声明 Redeclaration → 编译 FAILED）；5 个残留备份已移入 backup/，src 残留 0。
- 编译验证：gradle compileKotlin PASS（首次 1m 13s，二次 47s，error 均 0），备份移出后无 Redeclaration。
- 版本号：Models.kt / build.gradle.kts / WebUi.kt / Main.kt 均升 1.218。

## 13. 收尾清单（每次交付前逐项打勾）
- [ ] 版本号 7 处 + README 已升且无残留旧号
- [ ] 编译 `BUILD SUCCESSFUL`（带 --rerun-tasks）
- [ ] jar 已 scp 到服务器并 `docker compose up -d --build`
- [ ] /health 版本号正确 + 容器 healthy
- [ ] 前端静态 HTML grep 验证（新增类>0 / 删除类=0 / 菜单入口=1）
- [ ] 服务器备份 tgz 已生成
- [ ] **手机下载目录备份已生成（★ v1.318.9 新增，见 §13.1，必须做）**
- [ ] Git 提交 + push 成功（无敏感文件）
- [ ] Git tag + GitHub Release 已建（发布规范：commit/tag/push 后必须建 Release，不积压）
- [ ] 测试脚本/备份已清理（7天旧备份自动清）
- [ ] 记忆已存档（extended_memory_tools:create_memory）
> 文档版本：v1.318.9（2026-09-29 建立，v1.318.9 更新）
> 更新规则：每次踩新坑、改流程，第一时间补进本文件并 git 提交。

### 13.1 手机下载目录备份（★ 强制，每次开发完必做）

**目录**：`/storage/emulated/0/Download/Docker-QiTongGateway/`（= `/sdcard/Download/Docker-QiTongGateway/`，同一挂载）

**触发时机**：每次版本开发完成、编译通过、部署上线、Git 发布闭环**之后**，交付前必须执行。

**一条命令搞定**（脚本内已含自动清理，保留最近 3 个版本）：
```bash
cd /data/user/0/com.ai.assistance.operit/files/workspace/docker-qitong-111
bash tools/backup_release.sh            # 版本号自动从 Models.kt 读
bash tools/backup_release.sh 1.318.9    # 或显式指定
```

**产出（每个版本 4 个文件）**：
| 文件 | 内容 | 用途 |
|:--|:--|:--|
| `DockerQiTongGateway-v<VER>-src.zip` | 开源源码（git archive，零敏感） | 归档 / 交接给工程师 |
| `DockerQiTongGateway-v<VER>-jar.zip` | 编译产物 fatJar | 可直接解压部署，无需重编译 |
| `DockerQiTongGateway-v<VER>-bundle.zip` | 完整 Git 历史 bundle（`--all`） | `git clone bundle` 可完整还原仓库 |
| `DockerQiTongGateway-v<VER>.sha256` | 三者校验值 | 传输/归档后校验完整性 |

**保留策略（脚本自动执行）**：
- 按版本号归组，**只保留最新 3 个版本**的全部产物，第 4 个及更早的自动删除；
- 排序用 `sort -V -r`（版本号自然序，`1.318.10` 排在 `1.318.9` 之后，不会被误判）；
- 手动清理命令（万一要清空重来）：`rm -f /storage/emulated/0/Download/Docker-QiTongGateway/DockerQiTongGateway-v*-*`

**脚本内置的三道防线（防把半成品/密钥备份出去）**：
1. **工作区必须干净**：`git status` 有改动时交互询问；非交互环境（定时/后台）直接中止；
2. **jar 必须比源码新**：`find src -newer $JAR` 命中即拒绝备份，避免备份到「改了没编译」的版本；
3. **源码包敏感扫描**：`storePassword|keyPassword|ghp_*|github_pat_*` 命中即中止，绝不把密钥备份出去。

> ⚠️ 与旧目录的区别：`/sdcard/Download/QiTongGateway/` 是 **Android APP 版**的备份目录（`QiTongGateway-*.apk`、`src-v3.18.x.zip`），
> Docker 服务器版**一律用 `Docker-QiTongGateway/`**，两边不要混放。

## 14. v1.230 变更记录（2026-11-20）
- 六问题大修：模型试用 20s 超时兜底 / 终端文件管理器 listFiles=null 不再假空 / QQ+微信每次问答关键词查记忆注入【相关回忆】（Database 新增 searchQqBrainMemories/searchWxBrainMemories public 方法） / 模型单价 -1=永久免费（GatewayProxy 4 处） / 测速排行页「失败自动停用」「可用自动启用」两开关（speedTestOneModel 加 autoClose/autoEnable） / Key 默认隐藏 sk-****末尾4位
- v1.229 流式引擎 StreamChatEngine.kt 随本版一起上线（QQ/微信/公众号三端首调 stream=true）
- 到账规范：AdminJs 改动必须过 `python3 scripts/check_adminjs.py`；跨类访问 Database 私有 query 会被 Kotlin 编译拦截，需在 Database 加 public 包装方法（本次踩坑：QQ/微信记忆检索直接调用私有 query 编译 13 错，已收敛为 public 方法）

## 15. v1.231 变更记录（2026-11-21）
- 测速自动启停失效根因：后端 boolOf 只认 JsonPrimitive.isString，前端传 JSON 布尔 true 落入 else 永远 false → 统一改按 JsonPrimitive.content 判断（布尔 true 的 content 也是字符串 "true"）
- 停用模型进测速队列：getSpeedTestModels 由 getEnabledModels() 改 getModels() 全量；speedTestOneModel 停用模型也真测（只要求服务商启用），autoEnable 才有机
- 测速排行保留上次状况：getSpeedTestModels 带 healthCache 上次结果，前端 loadSpeedModels 直接渲染上次 正常/失败 + TTFT/TPS/总耗时 + 时间
- 模型页移除「自动全部测速」按钮 +「自动关闭失败模型」复选框 + runBatchSpeedTest/pollMdProgress 函数，批量测速统一到「测速排行」页；模型页保留每行健康展示
## 16. v1.282 变更记录（2026-11-30）

### 新增：Agent 运行时三层解耦骨架（断链根因治理 · 第一步）

**问题背景（用户原话：「哎 总是断 跑着跑着就断了」）**

v1.281 及之前，QQ / 微信 / 内置聊天三套 askModel 各自实现一份 Agent 循环：
- QQ：QqBotManager.kt 1949–2700 行，约 750 行单体函数
- 微信：WeixinBotManager.kt 646–1220 行，约 575 行，与 QQ 高度重复
- 内置聊天：AdminApi.kt 1318–1425 行，约 110 行简化版

同一语义写三遍，17 处 break 退出路径语义漂移，5 层超时链互不知情，
导致「跑着跑着就断了」且断点各不相同、无法统一复现与排查。

**方案：完全照 AstrBot 的三层架构做同构映射（不抄代码，学架构）**

新增包 `src/main/kotlin/com/qitong/gateway/agent/`：

| 文件 | 行数 | 对应 AstrBot | 职责 |
|---|---|---|---|
| AgentEvent.kt | 201 | Event / Result | 事件模型 + 渠道配置 + 8 种结束原因 |
| AgentTurn.kt | 163 | TurnState | 单轮状态机 + 统一停止判定 |
| AgentRunner.kt | 285 | ToolLoopAgentRunner | 循环本体（依赖全 lambda 注入） |

**核心设计约束**

1. agent 包 **零外部依赖**：不 import OkHttp / Ktor / Database / SandboxEngine，不持有渠道对象
2. 全部为不可变 data class，可安全跨线程
3. 不引入协程挂起语义，保持同步调用风格（与现有三渠道零摩擦）
4. 循环流程与 v1.281 QQ askModel 逐条对齐，**不做任何行为变更**

**断链治理的关键动作：17 个 break 收敛为 8 种 AgentEndReason**

COMPLETED / MAX_ROUNDS / TIMEOUT / USER_STOPPED / TOOL_BUDGET /
NO_CALL_FALLBACK / EMPTY_REPLY / ERROR

`AgentEndReason.isHealthy` 提供断链率统计口径（仅 COMPLETED 算健康），
后续每次 RunEnd 事件都能明确回答「为什么断了」。

**JVM 单测验证（8 个场景全 PASS）**

| 场景 | 验证点 | 结果 |
|---|---|---|
| S1 | 模型直接给答案 | COMPLETED / 1 轮 ✅ |
| S2 | 一轮工具 + 最终答案 | COMPLETED / 2 次模型调用 / 1 次工具 ✅ |
| S3 | 反复假调用 → 引导耗尽 | NO_CALL_FALLBACK / 2 次引导 ✅ |
| S4 | 永远返回工具调用 | MAX_ROUNDS / 8 轮 ✅ |
| S5 | callModel 抛异常 | ERROR / 仍返回非空文本 ✅ |
| S6 | 同签名重复调用 | 只执行 1 次（去重生效） ✅ |
| S7 | 停止信号立即触发 | USER_STOPPED / 模型零调用 ✅ |
| S8 | 时钟快进模拟超时 | TIMEOUT ✅ |

**编译记录**
- `gradle compileKotlin --offline` PASS（0 error 0 warning）
- `gradle fatJar --rerun-tasks --offline` PASS → qitong-gateway-1.282-all.jar（38M）

**踩坑记录**
- `RegexOption.DOT_MATCHES_ALL` 是 Regex 构造函数参数，**不能**作为 String.replace(Regex, String) 的第二参传入
- 手写 kotlinc 跑单测需配齐 6 件套：kotlin-compiler-embeddable / kotlin-stdlib / kotlin-script-runtime / kotlin-reflect / coroutines / trove4j，
  且编译器版本必须与项目 Kotlin 主版本一致（项目 2.3.10，用 2.0.20 会报 metadata 2.3.0 不兼容）
- offline 模式下 testImplementation 依赖无缓存，`gradle compileTestKotlin` 会失败，单测改用 java -cp 直调 K2JVMCompiler

**本版状态：骨架完成，不接入任何渠道，线上行为零变更。**

**下一步（v1.283）**
- QQ 渠道接入 AgentRunner：askModel 750 行收敛为「上下文组装 + 一行 runner.run()」
- v1.284：微信渠道接入
- v1.285：内置聊天渠道接入
- v1.286：ContextBuilder 抽离（上下文组装标准化）


---

## 测速类型标记与工具通道（v1.285 起）

### 能力位
| 位 | 值 | 含义 | 声明字段 | 探针 |
|---|---|---|---|---|
| TEXT | 1 | 文本 | 恒真 | `measureModel`（两轮重试） |
| VISION | 2 | 图片 | `supportsVision` | 1x1 PNG（`image_url`） |
| AUDIO | 4 | 语音 | `supportsAudio` | 60ms 静音 WAV（`input_audio`） |
| VIDEO | 8 | 视频 | `supportsVideo` | 1 帧 MP4（`video_url`） |
| TOOL | 16 | 工具/函数调用 | `supportsTool` | `tools=[get_time]` + `tool_choice=auto` |

- 通道数 = `Integer.bitCount(channelMask)`，只统计**实测通过**的通道。
- 前端三态：绿=实测通过；红=声明支持但上游不接受；灰=未声明/未测。

### 新增字段的迁移约定
1. 建表语句加列（新库）；
2. `migrateMultimodal()` 里加 `ALTER TABLE ... ADD COLUMN`（旧库，`runCatching` 包裹）；
3. `rowToModel` 读、`addModel/updateModel` 写、`AdminApi.saveModel` 解析；
4. `getSpeedTestModels` 暴露给前端。

### 测速目标 CRUD
- 添加：`POST /api/speedtest/targets` `{providerId, modelId, displayName, supports*, autoTest}`
  - 模型不存在 → 自动入库（归属=服务商属主）→ 立即测速；
  - 存在 → 按当前能力配置重测。
- 修改：`POST /api/models`（带 `id`，复用 `saveModel`）。
- 删除：`DELETE /api/models/{id}`。
- 单条测速：`POST /api/speedtest/one` `{providerId, modelId, autoAdd?}`。

> 注意：`supports*` 是**声明**，测速结果才是**事实**。声明了但实测红，说明上游不接受该模态内容块（常见于中转站只代理文本）。

---

## 17. v1.290 变更记录（2026-12-03）：安全统一层 + 真实时终端 + 智能体工作模式

### 17.1 SecurityGuard 使用规范（**新增路由必须遵守**）

文件：`src/main/kotlin/com/qitong/gateway/security/SecurityGuard.kt`（object，纯内存，零 DB）。

| 能力 | 调用方式 | 适用场景 |
|---|---|---|
| IP 限流 | `SecurityGuard.allowRate(ip, perMinute, scope)` → false 时回 429 | 任何可被匿名/低成本触发的路由 |
| 登录锁定 | `checkLoginBlocked(ip)` / `recordLoginFail(ip)` / `recordLoginSuccess(ip)` | 所有凭据校验入口 |
| SSRF 校验 | `validateOutboundUrl(url)` → null=通过，非 null=拒因 | **服务器代用户发请求**的一切场景 |
| 入站 token | `checkInboundToken(secret, token, channelId)`（常量时间比较） | 渠道回调/webhook |

铁律：
1. **新路由只要「能被外部触发且产生成本」（LLM 调用、外发 HTTP、磁盘写入），必须挂 `allowRate`**。
2. **凡是 URL 由用户提供、由服务器去 fetch 的功能，必须先过 `validateOutboundUrl`，并且 `followRedirects(false)`**（否则 302 到内网绕过校验）；响应体必须设上限。
3. 失败一律 fail-closed（抛异常时按拒绝处理），绝不「catch 后放行」。
4. IP 一律取 `call.request.local.remoteHost`；若将来上反向代理，需改为可信 `X-Forwarded-For` 首段，**不能直接信任整串**（可伪造）。
5. 内存表都有上限（IP 桶 20000），新增缓存表必须同样设上限 + 惰性清理。

### 17.2 实时终端（v1.290 起标准用法）

后端接口（全部 admin 权限）：

| 接口 | 用途 |
|---|---|
| `POST /api/terminal/run-async` `{cmd}` | 启动长命令，返回 `{taskId}`，立即返回不等执行 |
| `GET /api/terminal/stream?id=&offset=&token=` | SSE 增量流，300ms 一帧，`type: meta/out/ping/end` |
| `GET /api/terminal/async-status?id=` | 结构化轮询兜底（SSE 不可用时） |
| `GET /api/terminal/async-list` | 任务清单（排查） |
| `POST /api/terminal/async-stop` `{id}` | 主动中止（SIGTERM → 1.5s 后 SIGKILL） |

前端要点（踩坑已踩）：
- **SSE 必须把 token 放 query**：浏览器原生 `EventSource` 无法设置 `Authorization` 头，后端因此额外接受 `?token=`。不加 → 必然 401 → 静默降级成轮询（看似能用，实则没实时性）。
- SSE 必须设 `X-Accel-Buffering: no`，否则 nginx 反代会攒满缓冲区才吐，实时性归零。
- 每 20 个空帧发一次 `ping`，防中间代理 30s 空闲断连；服务端另加 30 分钟硬上限防连接永久占用。
- `EventSource.onerror` 必须降级为轮询，不能只 toast 报错（网络中断/鉴权失败都会触发）。

### 17.3 AgentWorkMode 灰度说明

`AgentEvent.kt` 的 `AgentWorkMode(planFirst, selfHeal, reflectEvery, maxPlanNudges)`：

| 预设 | 用于 | 说明 |
|---|---|---|
| `standard` | QQ / 微信 | 全开：规划 + 每 4 轮自检 + 自愈 + 2 次追问 |
| `planFirst=false, reflectEvery=0, maxPlanNudges=0` | 内置聊天 | 只保 selfHeal，避免首响变慢 |

**调参注意**：
- `reflectEvery` 太小（如 2）会显著增加 token 消耗与响应时长；建议 4~6。
- `maxPlanNudges` 每加 1 就多一轮模型调用，配合 `looksFinished()` 双判使用；**不要去掉 `looksFinished()` 直接无限追问**（会自嗨循环）。
- 失败重试按「工具签名」限次（`AgentTurn.retriedSigs`，每签名 1 次），**任何新增重试逻辑都必须带签名去重**，否则同一失败会被无限重试。
- 新增/修改 `AgentRunner` 循环时，改动后**必须**用 `looksFinished()` 与无进展检测双重约束，防止模型陷入「同工具同参数反复调」的死循环。

### 17.4 本版踩坑（写给未来的自己）

1. **AdminJs raw string 里嵌套引号是死亡陷阱**：`"""..."""` 内的 `\'` 与 `\\\'` 层数极易错，`node --check` 才会暴露，编译器不报。→ **改 AdminJs 后必须提取 JS 跑 `node --check`（全量拼接校验，不是单文件）**。本版 `docker ps --format '\t...'` 就因此把 JS 打坏，且首次 edit 还漏了一个 `}` 造成函数嵌套。
2. **编辑工具返回的 diff 会错位显示**：实际文件仍需 `read_file_part` 复核括号闭合，不能只信 diff。
3. **`cleanupAsync` 用 `startedAt` 计时是错的**：长任务刚结束就被清理 → 前端 404；应用 `lastOutputAt`。
4. 异步任务表没有容量护栏时，前端从未调用清理 → 长期运行必 OOM；现加 60/200 两档护栏。

## 18. v1.299 变更记录（2026-12-05）：智能调度大脑 + 模型额度卡密 + 订单可改删 + 套餐实时人数 + 服务商高级配置

### 18.1 新增文件

| 文件 | 职责 |
|---|---|
| `http/SmartDispatcher.kt` | qtai-sj 智能调度大脑。`isEnabled(db,uid)` / `brainModelKey(db,uid)` / `decide(db,uid,candidates)`。缓存 20s、超时 14s、候选白名单校验、失败返 null 走原排序 |

### 18.2 新增/变更数据表字段

| 表 | 新增字段 | 说明 |
|---|---|---|
| `providers` | `context_len` / `max_context_len` / `gen_params` / `rate_limit_rpm` / `max_concurrency` / `key_pool_enabled` / `key_pool` | 前 2 个单位 token（前端按 k 输入 ×1000）；`gen_params` 为 JSON 字符串 `{"max_tokens":{"enabled":true,"value":4096},...}`；`key_pool` 换行分隔 |
| `recharge_cards` | `kind` / `model_id` / `provider_id` / `quota_tokens` / `valid_days` | `kind` ∈ `balance` / `model_quota` |

迁移约定：一律 `ALTER TABLE ... ADD COLUMN`，执行前用 pragma 检查列是否已存在，重复执行安全。

### 18.3 新增接口

| 接口 | 权限 | 用途 |
|---|---|---|
| `GET/POST /api/qtai/dispatch` | 登录 | 查询 / 保存智能调度开关与大脑模型 |
| `POST /api/admin/subscription/update` | admin | 管理员修改订阅订单 |
| `POST /api/admin/subscription/delete` | admin | 单条/批量删除订阅订单 |
| `POST /api/admin/cards/delete` | admin | 多选删除卡密（body `{codes:[...]}`） |
| `POST /api/admin/cards/gen` | admin | 扩展支持 `kind/modelId/providerId/quotaTokens/validDays` |

### 18.4 关键语义（不可回退）

- **点灯不置顶**：`userForceModel` 只在不在池时 `add` 到尾，存在时只改 `active_model_key`。管理员分支同此。
- **卡密兑换模型额度卡**：写 `model_subscriptions`，`pack_name="卡密开通·<modelId>"`，**不动余额**。
- **`getPlanDefs` 实时统计**：`userCount` 按 `users.plan = code` 数，结果降序。
- **生成参数只注入含 `messages` 的请求**，`max_tokens` 受 `max_context_len` 收缩，避免影响 embedding/图片等接口。

---

## 19. v1.301 变更记录（2026-12-05）：QQ/微信机器人 Agent V2 落地

### 19.1 目录结构（新增包 `com.qitong.gateway.agent.v2`）

```
agent/v2/
  pipeline/       UnifiedBotEvent(Seg/Perm) · Stage/PipelineContext · PipelineScheduler · stages/BuiltinStages
  adapter/        Platform · PlatformCapability · PlatformAdapter(SPI) · BotAdapters(QQOfficial/WeChatIlink)
  runtime/        Plan/AgentTrace · AgentLoop · AgentLlm(QtaiPlanner) · SubAgentRunner · InterruptController
  tool/           annotations(Risk/Param) · ToolRegistry · ToolExecutor · tools/GatewayService · tools/GatewayTools
  sandbox/        SandboxJob · SandboxPool(三档后端)
  memory/         UserProfile · SessionSummarizer · FactExtractor · RecallPolicy
  scheduler/      OutboundSessionLedger · CronDispatcher
  skill/          SkillLoader
  db/             AgentV2Store
  AgentV2Runtime.kt   单例装配 + shouldTakeOver/takeOverAsync/testRun
```

### 19.2 接管开关（默认关闭，零影响）

| 配置键 | 含义 |
|---|---|
| `agent.v2.enabled` | `1` 开启接管；关闭时 `shouldTakeOver` 恒 false |
| `agent.v2.shadow` | `1` 影子模式：跑一遍但不接管回复 |
| `agent.v2.persona` | 人格提示词（拼进系统提示） |
| `agent.v2.groups` | 群白名单，逗号分隔；空=群聊必须 @ |

### 19.3 必须守住的五条红线（改这块前先读）

1. 不动 `/v1/*` 转发、故障转移、测速、计费 —— 全在 Agent V2 之外。
2. 沙盒护栏不许降级：DOCKER 档的 `--network none / 512m / 1cpu / pids 64 / read-only / tmpfs` 一个都不能删；PROOT 档的独立临时目录 + 清空环境变量 + ulimit 不许省；两档都不可用时必须显式 `NONE` 拒绝，**绝不许偷偷退化成宿主 `Runtime.exec`**。
3. 高危工具必须走 `ToolExecutor` 二次确认 + 审计落库；`Risk.CRITICAL` 仅 `Perm.OWNER`。
4. `host.terminal` 是 `Perm.OWNER` + `Risk.CRITICAL` + 只读白名单三重限制。
5. Pipeline 全程 `suspend`，禁止 `runBlocking`（会卡死事件循环）。

### 19.4 本版踩坑（写给未来的自己）

**踩坑 58：AdminJs 行级插入必须校验上下文行尾 `+` / `;`**
往 `AdminJs*.kt` 的三引号字符串里按行号插卡片时，插在 `'...' ;` 之后会造成语句断链（`SyntaxError: Invalid or unexpected token` 或静默白屏）。正确姿势：按行号定位 → 整行替换 → 把上一行行尾 `;` 改回 `+` → 新卡片末行写 `;`。改完必须跑 `node --check` 全量校验（本轮 468544 字符通过）。

**踩坑 59：容器内无 docker 时，沙盒必须显式降级而非退化**
线上容器实测：`which docker` 为空、`/var/run/docker.sock` 不存在、`unshare -n` 报 `Operation not permitted`。此时挂 `docker.sock` 进来等于把宿主 root 交给模型生成的代码，隔离性归零。正确做法是三档自适应 + `NONE` 档明确拒绝并告知原因。

**踩坑 60：宝塔式「巡检脚本」误报渲染失败**
排查「卡片没渲染」必须先取 `document.getElementById(...).innerHTML.length`，不能只信 browser snapshot 文本（快照可能是旧页面实例，显示「加载中...」但 DOM 早已 5 万字符）。

**踩坑 61：Kotlin 反射调工具方法必须按 KParameter 传参**
`fn.callSuspend(*map.values.toTypedArray())` 在「有可选参数未提供」时会位置错位，报 `Callable expects 5 arguments, but 4 were provided`。必须用 `fn.callSuspendBy(map)` / `fn.callBy(map)`（`kotlin.reflect.full` 的 KCallable 扩展，必须用接收者语法，写成包级函数调用会 Unresolved reference）。

**踩坑 62：可空参数 ≠ 必填参数**
`@Param(...) timeoutMs: String?` 没有默认值时，Kotlin 的 `KParameter.isOptional == false`，但它其实可以传 null。判定顺序必须是：有值 → `isOptional`（用默认值）→ `isMarkedNullable`（传 null）→ 才是真必填报错。否则模型首轮就被「缺少必填参数」打回，白烧一轮 token。

**踩坑 63：高危确认重入必须续跑同一 trace，且显式告知模型「已确认」**
重入时若新建 trace/history，模型看不到「我上一轮调过什么、被拦过什么」，会重新问用户一遍；同时必须在 history 里注入「用户已确认，请立即执行，不要再询问」，否则模型只读到「⚠️ 请回复确认」就继续问。另外「同一工具只放行一次」会造成参数修正后被二次拦截死循环 —— 应在本轮内对该工具持续放行（仅限该工具名）。

**踩坑 64：proot 的 `-b host:/work` 与 node 模块解析冲突**
proot 默认 rootfs 为 `/` 时宿主绝对路径本就直接可见；此时再 `-b host:/work` 并 `-w /work`，node v12 的 module loader 会用 realpath 解析到 `/work/main.js` 而实际文件在宿主路径 → `MODULE_NOT_FOUND`。正确做法：直接用宿主绝对路径做 cwd，不做多余绑定。另：不同版本 proot 支持的选项不同（线上 5.1.0 不认识 `--kill-on-exit`），必须运行时探测 `proot --help` 再拼参数。

**踩坑 65：镜像里没有解释器，沙盒就是摆设**
原 Dockerfile 只装 `curl proot tar xz-utils`，容器内**没有 python3 / node**，`sandbox.exec` 必然全失败。已补装 `python3 nodejs` + `ln -sf /usr/bin/python3 /usr/local/bin/python`。改 Dockerfile 后必须重建镜像或 `docker exec` 内补装，否则只换 jar 无效。

### 19.5 验收记录（2026-12-05 实测）

| 验收项 | 结果 |
|---|---|
| ①「把延迟最高的模型停用并告诉我原因」 | ✅ 4 步：listModels(648 个) → overview → listModels(search=Gemma-4-31B-IT) → disableModel → 回摘要含 TTFT≈20.2s / TPS≈2.6 依据 |
| ②「跑个 python 算 1~100 和」 | ✅ 沙盒 proot 实跑 exit=0 输出 5050；node 同样 exit=0；宿主无残留文件 |
| ③「停」 | ✅ 中断词精准识别；「停一下看看这个报错」不误判（继续正常处理） |
| ④ 高危确认闸门 | ✅ sandbox.exec(HIGH) 首次必拦，确认后放行并真实执行 |
| ⑤ 权限隔离 | ✅ 非 OWNER 的 schema 不含 `gateway.admin.*` / `host.terminal` |

> 验收用的 `autoConfirm` 只存在于 `POST /api/agent-v2/test-run`（后台试跑），线上真实会话永远走「确认」二字经 `PipelineScheduler.pendingConfirm` 重入。

### 19.6 踩坑 66：嵌套 view 容器 + 内联 display:none = 页面永久空白

**症状**：点「Agent 引擎」菜单，主内容区一片空白，浏览器控制台**零报错**（最难查的那类）。

**两个叠加的坑**：

1. **嵌套 view**：`<div id="view-subagent" class="view"><div id="view-agentv2" class="view" style="display:none"></div></div>`
   - `switchView(pg)` 只对目标容器 `classList.add('active')`，但**内联 `style="display:none"` 优先级高于 class**，永远不显示。
   - 所有 `view-*` 容器必须是 `main` 的**直接子级**，平级排列，谁都不许嵌套谁。

2. **父容器被 innerHTML 清空**：`loaders.subagent` 里有 `box.innerHTML = '...'`（box = `view-subagent`）。
   - 执行一次「子Agent」页 → 父容器 innerHTML 被整体重写 → 嵌套在里面的 `view-agentv2` DOM 节点**被物理删除**。
   - 之后点「Agent 引擎」：`$('view-agentv2')` 返回 `null` → loader 第一行 `if(!box) return;` → **静默退出，什么都不渲染**。这就是「空白 + 零报错」的根因。

**排查口诀**（下次遇到空白页先跑这三条）：
```js
// 1. 容器存在吗？
document.getElementById('view-xxx')            // null = 被删了
// 2. 它和 active 的关系？
document.querySelector('.view.active').id       // 是不是预期的那个
// 3. 容器里到底有没有东西？
document.getElementById('view-xxx').innerHTML.length   // 0 = loader 没跑或提前 return
```

**踩坑 67：单页多区块 → 一律改页签，别再纵向堆卡片**

Agent 引擎初版把所有卡片（状态/轨迹/沙盒/工具/技能/试跑）纵向堆在一个页面里，一屏塞不下、接口并行发 5 个请求、移动端要滑很久。

改成页签（复用已有 `.qq-tabs` + `.log-tab` 样式）后：
- 一次只渲染一个 pane，接口按需请求，首屏快。
- 结构：`loaders.xxx` 只画壳（标题 + 页签条 + `<div id="xxxPane">`），`renderPane()` 按当前 tab 分支渲染。
- 页签状态存模块级变量 `var _xxxTab = 'overview'`，切页签时 `querySelectorAll('.log-tab')` 按索引 index 对齐切换 `on` 类。

**踩坑 68：合并页面必须留旧路由别名**

把「子Agent」合并进「Agent 引擎」时，把 `loaders.subagent` 直接删掉会让老书签/旧链接跳过来时白屏。正确做法：
```js
loaders.subagent = function(){ _av2Tab = 'subagent'; switchView('agentv2'); };
```

**踩坑 69：前端 api() 默认 15s 超时，Agent 试跑必须单独放宽**

`api()` 默认 `timeout:15000`。Agent 试跑（含 LLM 规划 + 工具调用 + 沙盒执行）正常就要 30~60 秒，用默认值必然被 AbortController 中断并显示「网络错误」，看起来像功能坏了。
调用必须显式传：`api(url, {method:'POST', body:..., timeout:180000})`。

---

## 20. v1.318.10 变更记录（2026-12-25）：线上 UI 审计修复 —— 弹窗键盘避让失效 / 首页轮询风暴 / 字号过小

### 20.1 审计方式（本轮如何定位「听说还有 UI 问题」）
用户只说「听说 UI 有问题」，未给具体页面。按以下顺序自主取证，**不凭猜测改 CSS**：

1. `curl` 线上完整 HTML（约 62 万字节），抽出唯一 `<script>` 块单独 `node --check`，确认无语法错。
2. 本地起独立实例（`WEB_PORT=18091 GATEWAY_PORT=18891 DATA_DIR=/tmp/t2/data`）注入 admin 账号，
   逐页 `switchView()` 遍历 34 个 view，全部 `active` 正常、`window.__errs` 恒空 → 证明不是白屏/崩溃。
3. 因此转向 **CSS 层叠审计 + 轮询密度实测**：逐条检查同特异性下「后写的规则是否会推翻前面的功能规则」，
   以及首页同时挂了几条 `setInterval`、每条打哪个接口。

### 20.2 真缺陷 1（功能级）：`.modal-box{max-height:88dvh}` 把键盘避让规则整个覆盖
- 现象：手机软键盘弹出时，弹窗里的输入框/保存按钮仍被键盘挡住。
- 根因：`v1.313.7` 在 `@media (max-width:640px)` 内写了
  `.modal-box{max-height:min(92dvh, var(--vvh, 92dvh))}`（JS 把 `visualViewport.height` 写进 `--vvh`），
  但在**同一文件的媒体查询之后**又补了一条 `.modal-box{max-height:88dvh}` 兜底。
  两者特异性相同（单类），后者在源码更靠后 → 直接把 `--vvh` 逻辑覆盖成死代码。
- 修复：删除尾部那条兜底规则。88vh/88dvh 兜底在 `.modal-box` 基础声明里本来就有，不需要重复。
- **教训（新增铁律）**：写 CSS 兜底时，只要兜底规则在媒体查询之后、且选择器特异性不高于功能规则，
  就会静默废掉功能规则。兜底一律并入基础声明，或写在媒体查询内且置于功能规则之前。

### 20.3 真缺陷 2（性能级）：首页 3 条轮询循环打同一个接口
- 现象：首页卡顿、池灯位闪动。
- 根因：`AdminJs1.kt` 里 2 秒轮询同时调用
  `renderPoolLightsFromServer()` / `renderLiveModel()` / `renderChannelRuntime()`，
  三者各自 `api('/api/gateway/forced-pool/status')` → **每 2 秒并发 3 次相同请求**；
  叠加首屏初始化处同样重复调用 2 次。
- 修复（数据单源 + 纯渲染分离）：
  - 新增 `applyPoolStatus(d)`：唯一消费一次响应，内部依次驱动 `drawLiveModel(d)` / `drawChannelRuntime(d)`。
  - `drawLiveModel(d)` / `drawChannelRuntime(d)`：**纯渲染，不再发请求**。
  - `renderLiveModel()` / `renderChannelRuntime()`：保留为「取数 + 转交 draw」的兼容入口。
  - 2 秒轮询体与首屏初始化统一只调 `renderPoolLightsFromServer()` 一次。
- 效果：首页 `forced-pool/status` 请求量 **从每 2 秒 3 次降到 1 次**，首屏 3 次 → 1 次。
- **教训**：多个渲染函数各自 `api()` 是轮询风暴的常见来源。约定：**同一份数据只许一个函数持有取数职责，
  其余函数只接数据渲染**（`drawXxx(d)` 命名），轮询体只调用一个入口。

### 20.4 真缺陷 3（视觉级）：字号小于产品红线
- 用户明确红线：侧边栏与整体字号不得过小。
- 实测最小 9px（`.pool-move` 上下移按钮）、10px（`.side-brand-sub`、`.sort-ind`、`.chat-conv-ops .btn-ghost`、`.sg-caret`、`.msg-time`）。
- 修复：全部抬到 **≥11.5px**；关键可读项（`th` 表头、`.badge` 徽章、移动端模型选择器）抬到 **12px**。
  辅助信息（`.side-foot` 版本号、`.copy-tag`、`.cmdk-hint` 等）保持 11px 作为下限，不再往下压。

### 20.5 本轮改动文件
| 文件 | 改动 |
|---|---|
| `src/main/kotlin/com/qitong/gateway/WebUi.kt` | 删尾部 `modal-box` 覆盖规则；`--orange` → `--amber`；补 `.live-dot.pooled/.idle`；`.topbar/.content/.sidebar` 加 `env(safe-area-inset-top)` 避让；9 处字号抬升 |
| `src/main/kotlin/com/qitong/gateway/AdminJs1.kt` | 抽 `applyPoolStatus/drawLiveModel/drawChannelRuntime`；2s 轮询与首屏初始化各收敛为 1 次请求 |
| `src/main/kotlin/com/qitong/gateway/model/Models.kt` | 版本号 → `1.318.10` |
| `build.gradle.kts` | `version` → `1.318.10` |

### 20.6 环境变更提醒（本轮踩到，后续必看）
- **工作区路径已迁移**：现为
  `/storage/emulated/0/Operit2工作区/identities/identity-1797355260342-1606b276/docker-qitong-111`
  （旧 `/data/user/0/com.ai.assistance.operit/files/workspace/docker-qitong-111` 已不存在）。
- **Gradle 路径已变更**：现为 `/root/gradle-9.1.0/bin/gradle`（旧的 `/root/gradle/gradle-9.1.0/bin/gradle` 不存在）。JDK 21.0.13。
- **`--offline` 会失败**：迁移后 Gradle 缓存丢失，`org.jetbrains.kotlin.jvm:2.3.10` 的 plugin marker 只有 2.2.20。
  编译**不要带 `--offline`**，走阿里云/华为镜像（实测 marker 200 可下载）。首次联网编译约 7 分钟。
- **编译必须分离执行**：`setsid nohup ... > /tmp/gbN.log 2>&1 &`，再轮询 `grep EXIT= /tmp/gbN.log`，不要前台等。
- **文件工具路径**：`write_file/edit_file` 用**相对路径**（如 `src/...`）会落到真实工作区；
  传 `/storage/emulated/0/...` 绝对路径会被映射到插件数据隔离目录，改动不会进入真实工程。

### 20.7 部署记录与凭据（2026-12-25 v1.318.10 上线）
- 香港服务器：`103.23.149.120`（hostname `jiliwu`，x86_64）
- SSH 私钥位置：`/root/.ssh/hk_server_key`（ED25519，注释 `root@jiliwu`，已安装 chmod 600）
- 部署目录：`/opt/qitong-gateway`，容器 `qitong-ai-gateway`
- 端口：Web `18080`、网关 `18889`
- **本轮踩坑：环境迁移后 `/root/.ssh/` 被清空，私钥全丢，导致部署卡住数小时。**
  今后任何环境迁移后，第一件事必须核验 `/root/.ssh/hk_server_key` 是否存在，缺失立即向用户索取，
  不要先去做其他事。
- **compose.yaml 原先缺 `mem_limit`**（只有 Dockerfile 的 `-Xmx512m`，容器层无硬限制）。
  **最终定值 `mem_limit: 1280m`**。三轮演进留档，避免再次踩坑：
  - `768m`：5 分钟内冲到 764.8MiB/768MiB = **99.59%，濒临 OOM** → 不可用。
    （根因：`-Xmx512m` 之外的堆外内存——Metaspace / CodeCache / 线程栈 / 直接缓冲——合计约 730MB）
  - `1024m`：冷启动后稳态 602MiB，看似合格；但**运行 14 分钟后实测 855.7MiB/1GiB = 83.5%**，
    余量仅 168MB。实测堆内已用 436MB（`-Xmx512m` 上限）+ Metaspace 41MB + 堆外约 419MB
    → 1024m 结构性偏紧，一次突发流量就可能 OOM。
  - `1280m`：**真稳态 820MiB/1.25GiB = 64%**（重启后 3 分钟只测到 552MiB 是假象，
    堆需约 10 分钟爬到 `-Xmx512m` 上限附近才稳定），CPU 9~30%，host 可用 1206MB，零 OOM，
    余量 460MB。
  今后 `docker inspect <container> --format '{{.HostConfig.Memory}}'` 必须非 0 才算合规。
  **验收标准（按真实曲线）：重启后至少观察到 10 分钟，让堆爬到上限；
  稳态占用应低于 `mem_limit` 的 75%** —— `1280m` 下即 **< 960MiB**（实测 820MiB 达标）。
  ⚠️ 不要用「重启后 3 分钟的低水位」当稳态，会得出 43% 的假数据（本轮已踩）。
  注意 `1024m` 只是「刚好不倒」而非合规值（实测 852MiB = 83%），`768m` 更不可再用。
- 服务器端临时校验脚本勿留在 `/tmp`，本轮已产生的 `live.html` / `live.js` / `chat.json` 需清理。

---

## 21. v1.318.11 变更记录（2026-12-25）：群管功能五处缺陷修复

### 21.1 需求背景
用户下发世界书条目「群管 / 测试中」+ 单字指令「修」，未指明具体故障。
取证结论：「群管」二字在代码中 0 命中，该称呼对应 Docker 版的 **QQ机器人 → 群配置**
（`qq_groups` 表 + `QqBotManager` 群管命令 + `AdminJs5.kt` 群配置弹窗）。

**关键证据**：线上 `qq_logs` 表 50 条记录 **全部为 `bot_status` 类型**，
零条群管命令执行记录 —— 说明群管命令从未真正跑通过一次。

### 21.2 五处缺陷与根因

| # | 缺陷 | 严重度 | 根因 |
|---|---|---|---|
| 1 | `adminManage`（允许管理操作）只存不校验 | 高 | 字段存在数据库与 UI，但执行链路从不读它 |
| 2 | 群未登记时整条权限校验被跳过 | 高 | `if (gc != null && flag != true) return deny` —— `gc==null` 时条件为假，直接放行 |
| 3 | 卡片模式永远改不了 | 中 | API 忽略 `cardMode`、`/api/qq/groups` 白名单漏字段、UI 不传 |
| 4 | 中文连写命令（踢xxx）必然失败 | 高 | `matchBuiltin` 与执行处均要求空格分隔 |
| 5 | 群管无独立日志 type | 中 | 4 处日志全写 `command`，无法区分是否真执行 |

### 21.3 修复方案

**（1）新增统一闸门 `groupAdminDeny(groupOpenid, needFlag)`**
位于 `QqBotManager.kt` 的 `permLabel` 之前，三层判定全部 fail-closed：
```kotlin
// 群未在后台登记 -> 默认关闭（不再放行）
if (gc == null) return "本群未在后台登记，群管功能默认关闭"
// 总开关未开
if (gc.adminManage != true) return "已关闭『允许管理操作』总开关"
// 分项开关
if (needFlag == "mute" && gc.adminMute != true) return "已关闭『全员禁言』权限"
if (needFlag == "kick" && gc.adminKick != true) return "已关闭『踢人』权限"
return null // 放行
```
四个调用点（`mute_on` / `mute_off` / `members` / `kick`）统一改为：
```kotlin
groupAdminDeny(groupOpenid, "mute")?.let { send(it); return }
```

**（2）命令解析兼容中文连写**
`matchBuiltin` 中踢人分支依次尝试：空格分隔 → 中文冒号 → 英文冒号 → 直接跟在「踢/踢出」后。
执行处用 `split(Regex("[\\s@,，、]+")).firstOrNull { it.length >= 8 }` 剥离昵称干扰。

**（3）cardMode 全链路补齐**
`Main.kt` 的 `/api/qq/groups/update` 取值 + `/api/qq/groups` 白名单各补 `cardMode`；
`AdminJs5.kt` 群配置弹窗新增「💬 回复模式」区块（`ggCard` 复选框）并在提交 body 回传。

**（4）日志可分性**
4 处群管日志 type 由 `command` 改为 `group_admin`，便于线上直接 SQL 取证。

### 21.4 本轮改动文件
| 文件 | 改动 |
|---|---|
| `src/main/kotlin/com/qitong/gateway/qq/QqBotManager.kt` | +66/-13：新增 `groupAdminDeny`、4 处调用替换、命令解析兼容、日志 type |
| `src/main/kotlin/com/qitong/gateway/Main.kt` | +4/-2：`/api/qq/groups/update` 与白名单补 `cardMode` |
| `src/main/kotlin/com/qitong/gateway/AdminJs5.kt` | +4/-2：新增回复模式区块与复选框 |
| `src/main/kotlin/com/qitong/gateway/model/Models.kt` | 版本号 → `1.318.11` |
| `build.gradle.kts` | `version` → `1.318.11` |

### 21.5 验证记录（每项均为真实终端输出）

**JS 语法（防白屏必做）**：9 个 AdminJs*.kt 提取后 `node --check` 全部 OK，AdminJs5 66586 chars。

**编译**：
```
BUILD SUCCESSFUL in 4m 23s
EXIT=0
```
jar 41.0MB / `size=40573113` / `md5=8525d3fc5984fc346a054c654aecd2b9`
/ `sha256=24a087d6c001ab0f...`

**部署**（写前快照 `qitong-gateway.jar.bak-v131810-pre131811-20261225_080215`）：
```
docker compose up -d --no-build --force-recreate
-> Up 36 seconds (healthy)
```
服务器端 `size=40573113 / md5=8525d3fc...` 双吻合。

**线上验收**：
```
/api/status  -> 200, version=1.318.11, healthy
Application started in 0.842 seconds
err_count=0
/api/qq/groups 未登录 -> 401（预期行为）
```

**产物确认**（避免“改了没编进去”的假象）：
```bash
javap -p -cp qitong-gateway.jar com.qitong.gateway.qq.QqBotManager \
  | grep groupAdminDeny
-> private final java.lang.String groupAdminDeny(java.lang.String, java.lang.String);
```

### 21.6 本轮踩坑（后续必看）

1. **JAVA_HOME 路径**：`/root/jdk-21.0.13+11` **不存在**，真实路径为
   `/usr/lib/jvm/java-21-openjdk`（`java -version` 报 openjdk 21.0.13.1 alpine）。
   首次编译失败即因此，改后重编成功。

2. **`edit_file` 逐行删除陷阱**：编辑 `members` 块日志行时误删尾部
   `return` + `}` + `"kick" -> {` 三行。
   **教训：整块替换要带上下文尾部锚，改完立刻读文件复查结构。**

3. **sdcard 仓库写对象限制（老问题，复现）**：
   - `git add`/`commit` 直接写 loose object 失败（`unable to write .git/objects/xx/...`）
   - **可行解法**：
     ```bash
     export GIT_OBJECT_DIRECTORY=/tmp/objXXX
     export GIT_ALTERNATE_OBJECT_DIRECTORIES="$REPO/.git/objects"
     git add -A && git commit ...   # 对象写到 /tmp
     unset GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES   # 必须 unset，不能 export ""
     cp -r /tmp/objXXX/. "$REPO/.git/objects/"
     ```
   - ⚠️ `export GIT_OBJECT_DIRECTORY=""` 空值会让 git 认为 `.git` 无效，
     报 `not a git repository`。**必须用 `unset`**。
   - ⚠️ `/tmp` 与 sdcard 间 `cp` 会出现 `.l2s.tmp*` 符号链接循环告警（可忽略），
     事后 `find .git/objects -name '.l2s.tmp*' -delete` 清理。
   - 手机端无法写 **annotated tag**（`error: unable to write tag file`），
     只能用 lightweight tag：`git tag v1.318.11 <sha>`。

4. **手机直连 GitHub TLS 不通**（`OpenSSL SSL_read: unexpected eof`）：
   必须走服务器中转。服务器 `/root/.git-credentials` 完好（3 条 github 记录）。

5. **浅克隆方案最省时**（full clone 在大仓库会超时）：
   ```bash
   git init && git remote add origin <url>
   git fetch --depth=1 origin master    # 实测 ~40s
   git reset --hard FETCH_HEAD
   git am --3way /tmp/p131811.patch     # patch 15826 B, sha256 b904b22c...
   ```
   实测 `Tree` 两端一致（`04fbb1374b1fa9ff6c7f2c4e8a3869939a1ae47b`），
   内容等价，SHA 不同仅因 committer 时间（既定已知行为）。

### 21.7 发布记录
- GitHub master：`dc3a844` → `03b4f80`
- tag：`v1.318.11`（annotated，`f46f21ab`）
- Release：https://github.com/qtgf520/Docker-qitong-ai-gateway/releases/tag/v1.318.11
- 手机端：HEAD `bf8291a1`、TREE `04fbb137`、dirty=0、lightweight tag 已建

### 21.8 遗留待办（本轮未处理，非回归）
- 6 个模型 `context_window` 仍为 4096，偏小
- 旧备份目录 v1.314.0~v1.316.1 未清理
- `.git.bak_20261207_131539_ff`（186M）未删
- 线上 `deepseek-flash` 仅一个启用通道，持续 429 `resource pool tpm exhausted`

---

## 22. v1.318.12 变更记录（2026-12-27）：单选模型失败重试无效 / 最终返回空白

### 22.1 需求背景
用户反馈：**单独选某个模型时，该模型不行，等待重试没效果，最终返回空白数据**。
要求对齐 Android APP 版（`app621`，v3.18.51）的「强制切换 / 单选 / qtai-sj」实现。

APP 侧取证（已读完）：
- `gateway/KeyPoolManager.kt`：同 key 内层重试 `maxSameKeyRetries` 默认 **2**，
  `backoffMs(attempt) = 600ms << (attempt-1)`，上限 4000；429 时 `delay(min(backoff, rateLimitMaxWaitMs=2500))`；
  401/403/402 立刻换 key；5xx 同 key 快速重试。
- `service/GatewayForegroundService.kt`：`getSameModelRetry()` 默认 **2**（coerce 1..4）、
  `getRateLimitRetryDelayMs()` 默认 **2500**、`getKeyRetryDelayMs()` 默认 600、`getAutoFailover()` 默认 false。
- `gateway/OpenAiStreamCompat.kt`：`isEventStream / parseSseFrames / chatCompletionJsonToSse`
  —— **上游忽略 stream=true 回普通 JSON 时，本地转 SSE 再发**（Docker 版此前完全没有）。
- `gateway/GatewayService.kt` 的 `pipeNormalResponse`：`respBytes.isEmpty()` 直接抛异常触发故障转移；
  `pipeStreamResponse` 用 `isJson` 判定后走转换。

### 22.2 五处缺陷与根因（Docker 线上实测取证）

| # | 缺陷 | 严重度 | 根因 |
|---|---|---|---|
| A | 全部失败兜底流式响应**空白** | 最高 | `GatewayProxy.kt` 兜底 SSE 分支直接 `writeFully(chunk)` 写**裸 JSON**，缺 `data: ` 前缀；客户端按 SSE 解析一个帧都拿不到，紧接着又写 `data: [DONE]` → 用户看到空白 |
| B | 重试判定被**并发请求污染** | 高 | `lastUpstreamCode` 是 `GatewayProxy` 类级 `@Volatile` 字段，同一实例服务所有请求；请求 A 撞 429 写入后，请求 B 读到 429 → 白等重试 + 误记冷却 |
| C | 严格单模 + 无同名通道时**没有任何备选** | 高 | 线上 `deepseek-flash` 只有 1 条启用通道（P2），`sameModelOtherChannels` 必为空 → `poolExtended == attemptModels`，重试耗尽后直接落「全部失败」 |
| D | 上游回普通 JSON 给 SSE 客户端 → **空白** | 高 | Docker 版**不存在** `OpenAiStreamCompat` / `chatCompletionJsonToSse`（find/grep 均 0 命中），走 `respondJson` 把 JSON 原样发给 SSE 客户端 |
| E | 流式预读字节未计入 `downloadBytes` | 中 | 预读门控 `preBytes` 用 `writeFully` 直接发，但没累加 → 「只收到首块」的流会走到 `downloadBytes == 0L` 分支被误判「上游没数据」 |

线上日志佐证（重试**确有执行**，但重试耗尽仍空白）：
```
[Gateway] 上游限流 code=429 → 2::deepseek-flash 进入自动等待重试
[Gateway] 等待 1500ms 后重试同一模型（第 1/2 次限流重试）
[Gateway] 等待 3000ms 后重试同一模型（第 2/2 次限流重试）
```

### 22.3 修复方案

**（1）缺陷 A —— 兜底 SSE 加 `data: ` 前缀**（`GatewayProxy.kt` 全部失败分支）
```kotlin
writeFully(("data: " + chunk + "\n\n").toByteArray(Charsets.UTF_8))
```
同文件 v1.296b 早有同类教训注释：「SSE 必须带 `data: ` 前缀，否则客户端解析不到内容（显示空白）」。

**（2）缺陷 B —— 类级字段改按请求传递**
- 新增 `private class AttemptOutcome { @Volatile var code: Int = 0 }`；
- `forwardToUpstream(...)` 末位新增 `outcome: AttemptOutcome = AttemptOutcome()`，函数体内 4 处写入改为 `outcome.code = ...`；
- 调用端 `while (!success)` 前建 `val outcome = AttemptOutcome()`，每轮置 0；成功分支用 `outcome.code`；
- 循环外新增 `var finalUpstreamCode = 0`（每轮 `finalUpstreamCode = code`）供失败分类冷却读取；
- **彻底删除**类级 `lastUpstreamCode` 字段与全部写入点。

**（3）缺陷 C —— 默认值对齐 APP + 兜底提示可读**
- `same_model_retry` 默认 `1 → 2`，coerce 范围 `0..3 → 0..4`（对齐 APP `getSameModelRetry()`）；
- `upstream_retry_delay_ms` 默认 `1500 → 600`（对齐 APP `backoffMs` 基数 600ms）；
- 严格单模且无同名备选时打显式日志，运维一眼可见；
- 全部失败提示带真实失败原因：
  `429 → 上游限流（429，配额/TPM 已用尽）`、`402`、`401/403`、`404`、`504`、`5xx` + `lastError` 前 120 字。

**（4）缺陷 D —— 新增 `chatCompletionJsonToSse` + `respondSse`**
- `respondSse(call, bytes, status = 200)`：`respondBytesWriter(ContentType.Text.EventStream)` 直接写字节；
- `chatCompletionJsonToSse(body): ByteArray?`：解析 `choices[0].message`（content 支持字符串/多模态数组/top-level text），
  支持 **tool_calls-only** 合法形态（content 空但带 `tool_calls` 时不判空），产出
  content 帧 + finish 帧 + `data: [DONE]`；无 choices/无正文则返回 `null`；
- 调用点：非流式分支前插入 `if (stream) { ... } else { respondJson(...) }`；
  转换失败按语义失败处理（`markModelFailed` + `recordModelResult(false)` + `outcome.code = 0` + `return false`）→ 换下一个模型。

**（5）缺陷 E —— 预读字节计入 `downloadBytes`**
```kotlin
if (preBytes.isNotEmpty()) {
    writeFully(preBytes); flush()
    InFlightTracker.markStreaming(inflightReqId)
    downloadBytes += preBytes.size.toLong()   // ★ v1.318.12
}
```
另：JSON→SSE 分支补 `downloadBytes = sse.size.toLong(); recordTraffic(download = downloadBytes)`，与 else 分支对齐。

### 22.4 改动文件清单
- `src/main/kotlin/com/qitong/gateway/http/GatewayProxy.kt`（唯一代码改动文件）
- `src/main/kotlin/com/qitong/gateway/model/Models.kt`（版本号 1.318.11 → 1.318.12）
- `build.gradle.kts`（版本号同步）
- 备份：`/storage/emulated/0/Download/QiTongGateway-backup/备份_20261227_2300_v131811前_*.bak`

### 22.5 经验沉淀（防同类复现）
1. **SSE 出口必须带 `data: ` 前缀** —— 裸 JSON 一律视为缺陷（v1.296b 与 v1.318.12 两次踩）。
2. **任何 `@Volatile` 类级字段在单例 Proxy 里都是并发污染源** —— 涉及「本次请求」的状态一律用局部对象按请求传递。
3. **「上游回 JSON 给 SSE 客户端」必须本地转 SSE** —— 对齐 APP `OpenAiStreamCompat` 语义。
4. **兜底提示要带真实状态码与原因**，否则用户只能看到「不可用」，无法判断是配额打光还是网络不通。
5. **严格单模遇 429 时，同名其他通道是本模型唯一救命稻草**（模型名不变、点灯语义不变，只是换条线路）。

### 22.6 验证结果（冒烟实测）
本地 18091/18890 冒烟实例（独立 DB）+ 线上 103.23.149.120：

| 场景 | 请求 | 实测返回 |
|---|---|---|
| 全失败兜底 SSE | `stream=true` + 死 provider（127.0.0.1:1） | `data: {...content:"所有上游模型均不可用，已自动尝试：smoke-model 上游服务异常 502..."}` + `data: [DONE]` ✅ 不再空白 |
| 上游忽略 stream 回 JSON | `stream=true` + mock 返回 chat.completion | 本地转出 3 帧：content 帧 / finish_reason=stop 帧 / `data: [DONE]` ✅ |
| 线上部署 | `curl /api/status` | `version=1.318.12`，jar sha256 `c194e00b...28fad5` 与本地一致，容器 healthy ✅ |

编译：`gradle fatJar --no-daemon`（不能 `--offline`）→ BUILD SUCCESSFUL。
首次编译 4m28s；文案微调后二次编译 1m24s（1 task up-to-date）。

### 22.7 发布记录
- GitHub master：`a437968` → `fc7b240`（服务器中转 `git am --3way`，tree 哈希 `120acda2` 两端一致）
- tag：`v1.318.12`（annotated，`489d63e1`）
- Release：https://github.com/qtgf520/Docker-qitong-ai-gateway/releases/tag/v1.318.12 （id 499703253）
- 手机端：HEAD `68820e8d`、TREE `120acda2`、dirty=0
- 备份四件套：`/storage/emulated/0/Download/Docker-QiTongGateway/DockerQiTongGateway-v1.318.12-{src,jar,bundle}.zip + .sha256`（保留 1.318.12/11/10）
- 线上：`103.23.149.120:/opt/qitong-gateway`，旧 jar 备份只留 1 个（`qitong-gateway.jar.bak-v131811-20261227_231739`），`docker image prune` 已执行

### 22.8 本轮踩坑
1. `pkill -f 'smoke131812/mock.py'` 会把**当前 proot 会话**一起杀掉（命令行自身含匹配串）→ 后续清理改用精确 PID 或 `rm -rf` + 独立 kill，别用 `pkill -f` 带路径模式。
2. 手机本地直连 GitHub 不通 → 走服务器 `clone --depth=1` + `git am --3way` + push，**以 tree 哈希相等判内容等价**（服务器 committer 时间不同会生成新 SHA）。
3. `cp -rn /tmp/gwobj/* .git/objects/` 回拷会报 `Symbolic link loop`（proot l2s 临时文件），属噪声，对象实际已拷进去（`git log` 正常即说明对象可用）。


---

## 23. v1.318.13 变更记录（2026-12-28）：MCP 账号授权码打通 + 全站 MCP 管理 + 节点 MCP 标记

### 23.1 需求（用户原话要点）
1. MCP key 验证用**账号下 6 位数**验证，验证后**每次发话自动带上上下文**；MCP 可全部添加/删除；后台加一个**MCP 管理开关**，展示包含了哪些工具；QQ 绑定码改成**账号授权码绑定**（群里发授权码即可登录绑定，无需私聊，绑上自动获取账号信息）；别的机器人对接 MCP 需获取对方信息，**默认可以不带 key，不带 key 也能查询（只读）**。
2. 全部功能升级维护；后台全部设置；根据用户权限（6 位码或 key 绑定）才能具体权限操控；添加/删除/编辑/批量全都要；**MCP 功能要在首页标记「本站支持 MCP 对接」，且节点下面每个节点都支持**。
3. **md 版本更新要写上**（README + DEV_GUIDE 双写）。

### 23.2 设计取舍（方案对比）
| 维度 | 方案 A（采用）：统一 6 位授权码表 `mcp_tokens` | 方案 B：复用 `gateway_config` 的 `qq_bind_code_*` |
|---|---|---|
| 生命周期 | 长期有效、可轮换/停用/删除 | 一次性 5 分钟，过期即废 |
| 可追溯 | `last_used_at` 记录谁在用 | 无 |
| 一码多用 | 群绑定 + MCP 对接通用 | 只能绑定 |
| 迁移风险 | 新表，旧逻辑保留兼容分支 | 需改造既有键格式，易冲突 |

**结论**：采用 A，并为老「一次性绑定码」保留回落解析，老流程零影响。

### 23.3 改动清单
| 文件 | 改动 |
|---|---|
| `model/Models.kt` | `AppInfo.version` → `1.318.13` |
| `build.gradle.kts` | `version = "1.318.13"` |
| `db/Database.kt` | 新增 `mcp_tokens` 表 + 6 个方法（`ensureMcpToken` / `getMcpTokens` / `resolveMcpToken` / `setMcpTokenEnabled` / `deleteMcpToken` / `rotateMcpToken`）；追加 v1.318.13 更新日志 |
| `http/McpServer.kt` | `handle()` 增 `anonymous` / `accountLabel` 参数；全局开关校验（`mcp_server_enabled`）；`instructions` + `_context` 账号上下文注入；`toolsArray(isAdmin, anonymous)` 按身份裁剪；新增 `isReadOnlyTool()` / `accountContext()` |
| `Main.kt` | 新增 `resolveMcpAuth()` + `McpAuth`（6 位码 → API Key → 会话 → 匿名只读）；两处 `/mcp` 鉴权改造；新增 `/api/mcp/settings`（GET/POST）、`/api/mcp/tools-all`、`/api/mcp/tokens`（GET/POST）、`/api/mcp/tokens/toggle`、`DELETE /api/mcp/tokens/{code}`、`/api/mcp/batch`、`/api/mcp/nodes`；`/api/me/bind-code` 改为发长期授权码 |
| `sandbox/SandboxEngine.kt` | 动态 MCP 工具（含 `__`）权限提级为 `user/modify` |
| `qq/QqBotManager.kt` | `bind_code` 优先按授权码解析（回落旧码）；`matchBuiltin` 支持「账号授权码 / 授权码 / 绑定码」三种前缀 |
| `weixin/WeixinBotManager.kt` | 同上改造 |
| `pipeline/MessagePipeline.kt` / `PipelineGate.kt` | 白名单放行「账号授权码/授权码/绑定码」前缀，提示文案更新 |
| `AdminJs3.kt` | 个人中心卡片改「账号授权码」，文案与渲染全面改写（含 MCP 用法提示） |
| `AdminJs6.kt` | MCP 页重做：管理开关卡片 + 工具总览 + 全部工具清单 + 授权码管理卡片 + 服务器列表全选/批量 |
| `AdminJs1.kt` | 首页节点卡片加「本站支持 MCP 对接」徽章，每个节点行下给出 `/mcp` 地址 |
| `README.md` | 新增 v1.318.13 更新日志段 |

### 23.4 安全口径（新增铁律）
1. **匿名 = 只读**：`userId <= 0` 时 `tools/list` 只给 `risk_level=read && permission!=admin` 的工具；`tools/call` 命中非只读工具直接返回 `⛔` 提示，不执行。
2. **6 位码 = 完整账号身份**：`resolveMcpToken` 校验 6 位纯数字 + enabled=1 + 归属用户存在，命中写 `last_used_at`；`isAdmin` 取自用户 role，**不是硬编码**。
3. **管理开关关闭 → 全站拒绝**：`mcp_server_enabled=false` 时 `handle()` 首秒返回 JSON-RPC `-32003`，任何凭证都进不来。
4. **授权码只能操作自己的**：`/api/mcp/tokens/toggle` 与 `DELETE` 校验 `owner == u.id || u.role == admin`。

### 23.5 验证要点
- `tools/list` 三态：匿名（只读子集）/ 普通用户 / 管理员，数量递减关系正确。
- `tools/call` 匿名调写工具 → `isError=true` + `⛔` 文案。
- 6 位码鉴权：带码 → `_context` 出现用户名/角色/余额。
- 管理开关关闭后 `/mcp` 返回 -32003。
- 后台 5 个新端点全部 200（管理员），普通用户访问 `/api/mcp/settings` POST 403。
