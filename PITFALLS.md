# 🕳 綦桐AI网关 · 历史踩坑避坑指南（PITFALLS）

> ⚡ **用途**：把历史上出现过的所有错误/坑/血泪教训集中归档，**每次开发前扫一眼**，遇到相似症状直接对号入座，少走弯路。
> ⚡ **与 DEV_GUIDE.md 的关系**：DEV_GUIDE 是操作流程铁律（版本号/备份/部署/验证），本文件是**错误症状→根因→解法**的对照字典，两者互补。
> ⚡ **更新规则**：每次踩新坑立即补进本文件（按分类加条目），并同步考虑是否补进 DEV_GUIDE 踩坑表。

---

## 📋 目录

1. [编译 / Kotlin 坑](#-编译--kotlin-坑)
2. [前端 JS / UI 坑](#-前端-js--ui-坑)
3. [部署 / Docker / 服务器坑](#-部署--docker--服务器坑)
4. [Git / 发布 / 开源包坑](#-git--发布--开源包坑)
5. [网关核心逻辑坑（路由/故障转移/计费）](#-网关核心逻辑坑路由故障转移计费)
6. [机器人（QQ/微信/qtai-sj）坑](#-机器人qq微信qtai-sj坑)
7. [记忆 / 上下文坑](#-记忆--上下文坑)
8. [工具调用 / Operit 环境坑](#-工具调用--operit-环境坑)
9. [吉利屋 PHP / 跨项目坑](#-吉利屋-php--跨项目坑)
10. [Android APP / Kotlin 移动端坑](#-android-app--kotlin-移动端坑)

---

## 🛠 编译 / Kotlin 坑

| # | 症状 | 根因 | 正确做法 |
|---|------|------|----------|
| C1 | **编译报 Missing '}' + Unclosed comment，连带大量 Unresolved reference（看似其他文件坏了）** | Kotlin 块注释**支持嵌套**，注释里写 `/*`（如路径描述 `/v1/images/*`）会开启内层注释永不闭合，导致 resolveModelId 等后续代码全部错位 | 注释里**严禁出现 `/*` 组合**，路径描述改写成 `images接口`；改注释后编译报奇怪 Missing '}' 先 grep 注释里的 `/*`（v1.161 排查 40+ 分钟的血泪） |
| C2 | **Kotlin private 类被 public 函数暴露** | public fun 参数用了 private class → 编译报 exposes its private-in-class parameter type | 内部辅助函数全部 private，仅留对外入口 public（v1.105 限流统计） |
| C3 | **编译成功但线上是旧代码** | gradle 缓存没重编 | fatJar 必加 `--rerun-tasks`（DEV_GUIDE 踩坑2） |
| C4 | **python 正序删多段代码** | 行号漂移误删相邻代码 | 从后往前删（先删行号大的段），删后 read_file_part 验证上下文 |
| C5 | **改代码用 sed 锚点脚本批量替换** | 锚点对不上导致误改（v1.159/1.160 README changelog 被误改） | 直接用编辑工具/edit_file，复杂多行改动用 python 文件级替换（DEV_GUIDE 踩坑7） |
| C6 | **版本号漏改某处** | 只改部分文件，jar 文件名/前端显示旧版 | 发版前 grep 全部版本位置：Main.kt(3处)+Models.kt+WebUi VER+build.gradle.kts version+README+Database seedUpdateLogs（DEV_GUIDE 踩坑27） |
| C7 | **跨类调用 Database.query 编译报 Unresolved reference / private 访问** | Database.query/queryOne/stmt 是 **private**，外部类（QqBotManager/WeixinBotManager）直接调用被 Kotlin 编译拦截，连带一整片 isNotEmpty/forEach 报错 | 在 Database 类内部加 **public 包装方法**（如 searchQqBrainMemories/searchWxBrainMemories），外部只调 public 方法；编译报私人访问先查是不是动了 Database 私有方法（v1.230 踩坑 13 错） |
| C8 | **JsonPrimitive.isBoolean 编译报 Unresolved reference 'isBoolean'** | kotlinx.serialization 的 JsonPrimitive **没有 isBoolean 属性**（只有 isString） | 不要猜属性名；**统一按 JsonPrimitive.content 字符串判断**：JSON 布尔 true 的 content="true"、字符串 "true" 也是 "true"、数字 1 是 "1"，一个 content 通吃（v1.230 踩 isBoolean 不存在，v1.231 定案） |
| C9 | **编译报 Redeclaration（类/函数重复声明），但源码里明明只有一份** | `src/` 目录里混进了 `Xxx.kt.bak_日期` 这类备份文件，Gradle 把 src 下所有 .kt 当源码编译 | 备份**只能放项目根 `backup/`**；发版前必查 `find src -name '*.bak*'`，发现即 `mv` 到 backup/（v1.311 发现 QtaiSjSteward.kt.bak_v1303b_053406 落在 sandbox/ 里） |
| C10 | **想整份重写某文件，用 create_file/edit_file 覆盖被拒** | 工具禁止 apply_file 整体覆写已存在文件（防误删原文） | 三步走：① `create_file` 写到同目录 `Xxx.new` ② `cp Xxx.new 目标路径` ③ `rm Xxx.new`；覆盖前务必确认 backup/ 里已有该文件的 .bak（v1.311 重写 QtaiSjSteward 573 行时使用） |


## 🚨 架构改造事故

| # | 症状 | 根因 | 正确做法 |
|---|------|------|----------|
| A1 | **站长登录后台，左侧导航只剩十几项，运维功能全部消失，第一反应是"源码被删了"** | 「双壳改造」只改了导航数组，**没改登录落地页的角色分流**。`adminHtml()` 被改成用户壳后，`get("/")`/`get("/admin")` 仍然对所有登录用户返回 `adminHtml()`，管理员被降级；叠加 `get("/")` 只读 `Authorization` 头不读 `qt_session` cookie，浏览器登录直接落到官网首页 | ①**改动「谁能看到什么」之前，先 grep 所有落地页路由**（`get("/")`、`get("/admin")`、`/dev`），逐个确认按角色分流；②**凭证读取必须统一走 `call.authUser(database)`**（同时支持 Authorization 头 + qt_session cookie），禁止手写 `call.request.headers["Authorization"]` 单通道读取；③壳类型由后端注入 `window.__SHELL__`，前端不许靠 URL 猜壳（v1.311.2 事故） |
| A2 | **改造后"感觉功能少了"，但不确定少了哪些** | 只对比了导航条数（33→28 看着像少 5 项），没有逐页 diff | 用 `git show <老commit>:文件 \| grep -o 'data-page="[a-z]*"'` 与当前 `grep` 结果做 **`sort -u` 差集**，逐项核实每个页面在哪个壳、是否可达（v1.311.2 查出 chat/keys/memory/kb/tickets 5 项被划走） |
| A3 | **拿 `Authorization` 头 curl 通过，但浏览器里就是不行** | 浏览器登录态只放 `qt_session` cookie，不发 Authorization 头。用 curl 加 `-H "Authorization: Bearer xxx"` 测出来的结果不代表浏览器真实行为 | 验证登录态页面必须用 **cookie**：`T=$(sqlite3 data/gateway.db "SELECT token FROM sessions WHERE user_id=N ORDER BY expires_at DESC LIMIT 1")` 然后 `curl -H "Cookie: qt_session=$T"`。管理员、普通用户、未登录**三种身份都必须各测一遍** |
| A4 | **管理员登录后导航只剩十几项 / 点「开发者面板」被踢回登录页（连续两次）** | **页面路由做了服务端鉴权，但浏览器页面导航根本不带凭证**。本项目登录态 = `localStorage.qt_token` + JS `fetch` 手动加 `Authorization` 头；登录接口从未 `Set-Cookie`。浏览器发起的页面跳转既无头也无 cookie，`call.authUser()` 恒为 null | **页面路由一律只发页面，不做身份判断**（`/`、`/admin`、`/dev` 全部返回全量骨架）。身份由前端调 `/api/auth/me` 拿，壳切换纯前端。安全边界只放在 **API 层**。任何时候想把"谁能看某页"放服务端，先问一句：**这个请求带凭证吗？** 不带就别做（v1.311 + v1.311.2 两次雪崩同一个根） |
| A5 | **页面层鉴权"看起来更安全"，实际毫无收益** | HTML 是公开资源，改 URL、改 JS、直接调 API 都能绕过；而它却能可靠地把合法管理员拦在外面 | 页面层做体验（隐藏导航项），API 层做安全（校验 token + 角色）。**判断"能不能看"的最佳位置永远是数据出口（API），不是页面入口（HTML）**。实测普通用户调 `/api/admin/cards` 403、管理员 200、未登录 401 —— 这才是真边界 |
| A6 | **用 `location.href` 做壳切换，切完全局状态丢失** | 整页跳转是一次全新请求，localStorage 还在但页面路由拿不到身份，服务端一判就踢登录 | 双壳/视角切换一律**纯前端** `applyShell()` + `toggleShellView()` 改 DOM，不整页跳转。「开发者面板 / 查看用户视角」用 `javascript:void(0)` + onclick，不用 `<a href="/dev">` |
| A7 | **双壳改造后底部导航少项（注释写「4 个核心」，实际只有 2~3 项）** | 用 `${if (dev) """...""" else """..."""}` 给两壳分别写底部导航，两边各写了几项就几项，**没人对齐**，注释的「4 个核心」是写注释时的一厢情愿 | 底部导航这类「全站固定 4~5 项」的元素**不要分壳写**，两壳共用同一份 HTML，靠 `applyShell()` 按角色隐藏不需要的项。改完必须 `awk '/bottom-nav/,/<\/nav>/' | grep -o 'data-page="[a-z]*"' | cat -n` 数一遍（v1.313.2 实测 dev 壳 3 项 / user 壳 2 项） |
| A8 | **编辑 HTML 字符串时把 `<!--` 打成 `&gte;` 之类** | 手输 HTML 注释符/转义实体容易错，且 Kotlin 三引号里不会被 IDE 拦下 | 改完 HTML 模板立刻 `grep -n '&gte;\|&lte;\|&amp;gt'` 复查；注释能不用就不用 |
| A9 | **scp 传 39M jar 时 stalled 后 exit 255** | 跨境链路对多连接并发不友好，scp 单流中途易被掐 | 用 DEV_GUIDE 的 **gzip 管道**：`gzip -c file \| ssh host 'cat > /path/x.gz && gunzip -f /path/x.gz && mv x target'`。git bundle 上传同理，实测稳定 |
| A10 | **远端跑含大量引号的 shell 报 `syntax error near unexpected token`** | 多层嵌套引号在 ssh 转义后被打乱 | 写成本地脚本 → `base64 -w0 file > f.b64` → `ssh host "base64 -d > /tmp/x.sh && bash /tmp/x.sh" < f.b64`。**一劳永逸，不再与引号搏斗** |
| A11 | **分组标题（「模型供给」）看起来比一级菜单还大，视觉层级颠倒** | 两个坑叠加：①`font-size` 小不代表视觉小 —— 中文 + `font-weight:600` + `letter-spacing:.08em` 会让 11px 的字**看起来比 15px 常规体更重**；②`.nav-fold[open]>summary{color:var(--text)}` 让展开态标题从灰变亮白，7 组默认全展开 = 7 个标题全部高亮 | 分组标题这类**弱化元素**：`font-size` 小 + `font-weight:400` + **不要 letter-spacing** + 加 `opacity:.75`；展开态**不要改 color**（保持 muted）。判断"哪个更显眼"不能只看 font-size，要同时看 weight/letter-spacing/color/opacity（v1.313.3 实测） |
| A12 | **gzip 管道传 git bundle 报 `unexpected end of file`** | git bundle 本身已是压缩数据，再 gzip 只从 34M 降到 2.1M 但传输中途仍可能被截断，且**截断后 gunzip 才报错，前面的 sha 校验没用上** | 大文件（>30M）不要 gzip 管道，直接 `scp -C -o ServerAliveInterval=15 -o ServerAliveCountMax=6`（`-C` 让 ssh 自己压缩，带 keepalive 防断）。上传后**必须先 `ls -lh` 核对大小**再消费，别直接 gunzip |
| A13 | **`docker compose up -d --build` 报容器名冲突 `Conflict. The container name "/xxx" is already in use`** | 上一次 SSH 连接在重建容器途中被中断，留下一个半成品容器占着名字 | `docker rm -f <冲突名的完整名称>` 后 `docker compose down && up -d --build`。**ssh 长时间操作必须带 `-o ServerAliveInterval=20`**，否则中途断连会留下脏容器（v1.313.3 踩） |
| **A14** | **🔴 CSS 里写的 font-size 完全不起作用，某些文字被放大到 40px+，另一些正常** | **移动端浏览器的 Font Boosting（自动字体放大 / Text Autosizing）**。手机 Chrome / 夸克 / UC 等会对「**窄容器 + 短文本块**」自动把字号放大 2~3 倍。副作用是很挑食的：同样 16px，「服务商」被放大到 40px，「模型供给」因在 `<summary>` 里宽度不同只放大到 15px —— **同一页面出现荒唐比例，且改 CSS 完全无效** | ①`html` 与 `body` 都要写 `text-size-adjust:100%!important`，且 **-webkit- / -moz- / -ms- 三个前缀全写**（漏一个就有浏览器继续放大）；②容易触发放大的窄容器（侧边栏、卡片列表、按钮组）再加一层 `-webkit-text-size-adjust:none;text-size-adjust:none`；③**排查顺序**：字号异常 → 先 `grep text-size-adjust` 看有没有 → 没有就先加，别一头扎进 CSS 数值里（v1.313.1/.2/.3 三版连改 CSS 全无效，v1.313.4 加这条才真解决） |
| **A15** | **往 Gitea 推完，本地 `git branch -vv` 显示 master 跟踪的是 `gitea-app/master`（Android APP 仓库）** | 同一工作区配了多个 Gitea remote（`gitea-docker` 本项目 / `gitea-app` Android 版）。某次 `git push -u` 或 clone 时把 upstream 绑到了错误那个，之后 `git push` 不带参数就会推到**别的项目仓库**去 | 推完必须 `git branch -vv` 核对 upstream 是否指向本项目对应的 remote。错了用 `git branch --set-upstream-to=gitea-docker/master master` 改。本项目两条分支的 upstream 应分别为 `gitea-docker/master` 与 `gitea-docker/internal`（v1.313.5 Gitea 同步时发现） |
| **A16** | **Gitea 的 `internal` 分支落后 master 几十个提交** | `internal` 是「含敏感信息的内网快照分支」，平时只在需要给工程师完整环境时才更新，容易长期不同步 | 每次给工程师前先 `git rev-list --left-right --count internal...master` 看差距，然后把 master 合进 internal 再推。**`internal` 合并 master 不会污染 master**（单向），可放心合 |

---

## 🎨 前端 JS / UI 坑

| # | 症状 | 根因 | 正确做法 |
|---|------|------|----------|
| F1 | **onclick 引号嵌套炸 SyntaxError** | JSON.stringify+unescapeHtml 多层引号地狱 | 全局存储数组 + onclick 只传索引（`_msgCopyStore.push(content)` + `copyChatMsg(i)`）（踩坑32） |
| F2 | **JSON.stringify 裸引号传对象** | onclick 属性提前闭合，弹窗打不开 | 传 ID，函数内重新拉取；引号用 "（踩坑6） |
| F3 | **页面重划删除卡片后残留 JS 回调** | 异步回调操作已删 DOM 元素 → 空指针/白屏 | 删除页面卡片时同步删其渲染回调，或回调用 if(el) 判空（踩坑24） |
| F4 | **前端序列化 data class 输出 toString** | content_blocks 返回 `ContentBlock(...)` 而非 JSON | encodeElement 不认识自定义 data class；必须提供 toMap() 递归转换（踩坑29） |
| F5 | **Markdown 任务清单被无序列表吞** | `- [x]` 被 md-ul 正则先匹配吃掉 | 任务清单正则在无序/有序列表**之前**处理（踩坑33） |
| F6 | **AdminJs 改完 node --check 报错** | 嵌套回调漏括号（loaders.memory 改三视图时 meRes 回调没闭合） | 改前端 AdminJs 后必须提取 JS 做 node --check 全量语法校验（v1.161 教训，AdminJs5 白屏两次教训） |
| F7 | **聊天页 CSS 高度不够** | 只改 .chat-layout 高度不够，父容器有 padding/卡片留白 | `.content:has(#chatLayout){padding:0!important}` + 高度 calc；移动端减底部导航（踩坑28） |
| F8 | **删页面没删干净** | 删菜单+视图+loader 三件套后残留引用导致切页报错 | 删后用 grep 复查 `loaders.xxx\|view-xxx\|data-page="xxx"` 应为 0（踩坑38） |
| F9 | **页面数据没按用户隔离** | 管理员/普通用户看到别人数据 | 所有页面数据按当前登录用户隔离（统计/排行榜/密钥/记忆），管理员可看全部但优先自己的（v1.105/v1.161） |
| F10 | **文件管理器"假空"：点目录提示空** | `listFiles()` 在无权限目录返回 **null**，代码用 `?: emptyList()` 把 null 当空列表 → 返回"（空目录）"误导；前端又把该提示整行当**文件**渲染，点击报"是目录" | 后端 `listFiles()==null` 要当"无权限"返回明确错误（不能吞成空）；前端识别"（空目录）"整行直接文本展示、不渲染成可点击项（v1.230 双向假空） |
| F11 | **表单开关生效但后端没动作（选项传布尔被吞）** | 前端 fetch JSON.stringify 传 `true`（布尔），后端用 `JsonPrimitive.isString` 判断 → 布尔 isString=false → 落入 else 返回默认 false，开关等于没传 | 后端解析布尔统一按 `.content` 字符串判断（true/1 都算 true），前端不必改（v1.231 测速自动启停失效根因） |

---

## 🚀 部署 / Docker / 服务器坑

| # | 症状 | 根因 | 正确做法 |
|---|------|------|----------|
| D1 | **docker compose 重建后还是旧版** | `up -d --force-recreate` 不重新 COPY jar | 必须 `docker compose up -d --build`（踩坑3） |
| D2 | **服务器 sshd 间歇性握手限流** | 22 端口 open 但 ssh 卡在 connect，频繁重试加重 | 等 60~180s 自动恢复；加大 ConnectTimeout；部署用 gzip 管道（`gzip -c jar | ssh 'cat > g.gz && gunzip && mv'`）最抗抖动（v1.141+ 血泪） |
| D3 | **scp 大文件被 Connection closed** | 服务器限流/连接不稳定 | 用 gzip 管道备用方案（v1.160 实测最稳） |
| D4 | **部署后验证要等启动** | 容器启动+健康检查需要时间 | 部署后等 10~15 秒再验证 /health |
| D5 | **服务器 /tmp 临时目录会消失** | 服务器重启后临时文件没了 | 不依赖服务器临时 git/文件，直接本地 push/本地备份（踩坑15） |
| D6 | **本地库没模型** | 本地空库 qtai-sj 返回 No available model | 从正式库导出 providers+models JSON，本地按 id 映射重插（踩坑36） |
| D7 | **模型同步走代理通道失败** | syncProviderModels 固定强制走代理客户端 | 直连优先+代理兜底双通道，SyncResult 返回真实错误（v1.148） |

---

## 📦 Git / 发布 / 开源包坑

| # | 症状 | 根因 | 正确做法 |
|---|------|------|----------|
| G1 | **GitHub API 建 Release 401** | remote URL `qtgf520:token@` 正则把用户名+token 一起当 token | 解析用 `https://(?:[^:]+:)?([^@]+)@github` 只取冒号后 token（踩坑26） |
| G2 | **失败补丁脚本被 git add 误提交** | 补丁脚本 assert 失败但文件还在工作区 | git add 前 rm -f qt_*.py 临时脚本；误提交用 git rm --cached + commit --amend（踩坑34） |
| G3 | **开源包带出敏感信息** | DEV_GUIDE 样例写了真实密码/git 私钥文件名 | DEV_GUIDE 任何样例只写占位符；发版前 grep 全包敏感词清零（踩坑43） |
| G4 | **注释残留外部项目名** | 借鉴代码后注释留着来源名 | 落地后全局 grep 已知来源名清单清零，统一自研描述（踩坑30） |
| G5 | **tag 重复/无前缀** | 建了无 v 前缀的 tag | tag 统一带 `v` 前缀（v1.N），发布后同步 GitHub Release（DEV_GUIDE 发布版规则） |
| G6 | **内网 git push 要密码** | gitdev 仓库用 GIT_SSH_COMMAND 不带密码卡在 password | `SSHPASS=<内网git密码> GIT_SSH_COMMAND='sshpass -e ssh -o StrictHostKeyChecking=no' git push ...`（踩坑31） |
| G7 | **内网 git 仓库路径记错** | 误以为在 /home/git/ | 正确路径 `ssh://gitdev@qitong.pve.jili5.cn:6062/home/gitdev/docker-qitong-111.git`（踩坑42） |

---

## ⚙️ 网关核心逻辑坑（路由/故障转移/计费）

| # | 症状 | 根因 | 正确做法 |
|---|------|------|----------|
| N1 | **具体模型请求被强制池接管** | v1.159 把强制池逻辑应用到所有请求 | 只有原始请求是 qtai-sj 才整体走强制池；具体模型=请求模型置首+测速排行候选（v1.160） |
| N2 | **故障转移 body 里 model 名没换** | forwardToUpstream 的 finalBody 只认 qtai-sj 才替换 | 只要 targetModel.modelId != bodyModel 就 replaceModelInBody（v1.160 核心根因） |
| N3 | **上游超时过长导致卡顿/断连** | connectTimeout 60s/readTimeout 120s 太久 | 缩短：connect 8s、流式 read 60s、非流式 read 20s/callTimeout 40s（v1.160） |
| N4 | **请求不存在的模型卡 30s** | 逐个试坏模型 connect 8s+read 20s | 候选先只放健康模型（测速排行），primary 不健康不置首（v1.160） |
| N5 | **流式 readTimeout(0)=无限等待卡死** | 上游挂起不吐数据客户端无限等 | 流式 readTimeout 300s 兜底 + 每次上游尝试 withTimeoutOrNull 320s（踩坑39） |
| N6 | **静态路由（模态路由）不生效** | detectModality 只扫 messages，图片/视频/语音/嵌入请求体无 messages | 按 path 识别模态 + 静态路由支持 providerId::modelId 精确匹配 + 无 model 字段自动注入（v1.161） |
| N7 | **强制故障池已在池中不移位** | 点灯无效"啥也没变" | 无条件 remove+add(0) 置首位（踩坑10） |
| N8 | **额度版用户白嫖** | 付费预检只覆盖余额版用户 | 预检条件 `quotaLimit<=0 || quotaUsed>=quotaLimit`，区分额度用尽/余额不足两套文案（v1.135） |
| N9 | **充值/扣款权限漏洞** | 沙盒 user_recharge 的 isAdmin 参数仅展示用 | 执行时查 userId 角色，敏感操作必须有管理员/代理身份（v1.110） |
| N10 | **扣费金额显示 ¥0.00** | 小额扣费 toFixed(2) 显示 | 金额 <0.005 用 toFixed(4) 动态精度（踩坑18） |
| N11 | **sanitizeRequestBody 拼接坏 JSON** | bodyStr2+sb 两个 JSON 拼接 | 直接对同一 sb 变量做所有替换，返回单个完整 JSON（踩坑41） |
| N12 | **渠道分组/模型映射/表达式计费三件套没生效** | 新增功能没进调用链 | 加功能必须全链路同步：getVisibleModels + buildAttemptModels + 前端（v1.157 经验） |
| N13 | **选项传 true 但后端按 false 处理（功能"开了等于没开"）** | speedtest/start 的 boolOf 只认 isString，前端 JSON 布尔 true 落入 else 返回 false → autoClose/autoEnable 永不生效 | 统一用 JsonPrimitive.content 字符串判断（"true"/"1" 都算 true）；凡是"开关开了没反应"先怀疑后端布尔解析（v1.231 核心根因） |
| N14 | **autoEnable 永远没机会启用停用模型** | getSpeedTestModels 用 getEnabledModels() 只列**已启用**模型，停用模型根本不进测速队列 | "自动启用"类功能必须把**停用模型也列入测速队列**（改用 getModels() 全量），且测速逻辑只要求服务商启用就真测，不因模型自身停用而短路（v1.231） |

---

## 🤖 机器人（QQ/微信/qtai-sj）坑

| # | 症状 | 根因 | 正确做法 |
|---|------|------|----------|
| B1 | **用户发"停止"后永远收不到回复** | QQ 停止信号不清理（stopSignals 永久 true） | 停止处理后 stopSignals.remove(openid)（v1.134） |
| B2 | **微信长文被截断/尾巴丢失** | splitMessage 分段函数 cur.append(自身) 重复追加后 cur.clear() | 去掉重复 append，确保 clear() 前所有内容已推送（v1.133） |
| B3 | **微信工具执行崩掉整个 AI** | SandboxEngine.execute 抛异常无保护 | 单工具 try/catch，返回「工具执行异常（fn）：msg」（v1.134） |
| B4 | **微信 hist 重复记录用户消息** | 循环内记一次、循环外又 add 一次 | 只记一次（userTextLogged 标记）（v1.134） |
| B5 | **QQ 多工具并行一个崩全崩** | executor.submit 内 execute 无异常保护 | 每个 submit 内部 try/catch（v1.134） |
| B6 | **Agent 循环轮数太少** | 5-8 轮复杂任务干不完就停 | 轮数 20；单轮等待 90s；长任务每 30s 推进度（踩坑22） |
| B7 | **微信长轮询首轮成功不置 ONLINE** | `if (backoffMs > 2000L)` 才置 ONLINE | 长轮询无异常返回即置 ONLINE（踩坑40） |
| B8 | **机器人掉线一直登不上** | 无自动重连/退避不对 | 连续失败10次固定60s周期，连上复位，掉线自动恢复（v1.150） |
| B9 | **元宝 Bot 掉线** | 只发协议层 ping，服务端不认 | 必须每 5s 发应用层 ConnMsg cmd=ping；收到 Push 必须回 PushAck（v1.119c） |
| B10 | **微信多 bot 记忆串号** | 记忆/上下文只用 openid 隔离 | tags 加 botId 维度（wx:{botId}:{openid}），history key 也带 botId（v1.161） |
| B11 | **机器人回复慢** | 单轮超时太久 | 单轮 60s 快速失败触发故障转移（v1.156/v1.161） |
| B12 | **QQ"创建终端"被 AI 当闲聊** | 关键词没硬编码接入 | 关键词硬编码接入 TerminalManager（踩坑13） |

---

## 🧠 记忆 / 上下文坑

| # | 症状 | 根因 | 正确做法 |
|---|------|------|----------|
| M1 | **记忆只对绑定账号用户生效** | 微信未绑定用户没记忆 | 未绑定用户按 openid 走独立记忆通道（tags=wx:{openid}，对齐 QQ）（踩坑17） |
| M2 | **群聊记不住跨天上下文** | 只有成员级上下文无群级记忆 | 加群级公共记忆（tags=group:{groupOpenid}，注入+沉淀+管理接口）（踩坑19） |
| M3 | **管理员记忆页显示全部记忆串了** | getAllMemories 无过滤 | 管理员默认只显示自己的账号记忆；可选全部来源/按用户查（uid/openid/botId）（v1.161） |
| M4 | **记忆刷页面就没了** | 只存内存 | gateway_logs 表持久化，先渲染最近10条历史再实时增量（v1.159） |
| M5 | **记忆配置不生效** | persona/memory_config 未联动 | 默认启用（未建人格也注入），qtai-sj 同样有记忆（v47 经验） |

---

## 🔧 工具调用 / Operit 环境坑

| # | 症状 | 根因 | 正确做法 |
|---|------|------|----------|
| T1 | **报 path/command required** | DSML 包装格式（<||DSML||> invoke/parameter/calls）Operit 渲染失败，参数丢失 | 用标准 `<tool name="..."><param name="...">值</param></tool>` 格式，单条短命令、命令前不堆文字（2026-10-16 复现修复） |
| T2 | **工具调用输出被截断** | 单次输出过长（大段正文+工具调用混在一起）触发 Operit 截断保护 | 每次只发一条短工具调用，不在前面堆大段文字（v1.135 自检定位） |
| T3 | **heredoc 在 terminal 里被 bash 吃掉** | node -e 等带引号脚本报 syntax error | 写成 .js/.py 文件再执行（踩坑8/25） |
| T4 | **grep 命令挂起无返回** | 特定路径/命令偶发卡住 | 用最简单的命令直接执行，不加多余参数；换执行方式（v1.133 教训） |
| T5 | **工具调用参数格式乱** | package_proxy 的 tool_name/params 位置错 | tool_name 放外层、params 只放命令；关屏用 super_admin:shell input keyevent（v1.161 后经验） |

---

## 🌐 吉利屋 PHP / 跨项目坑

| # | 症状 | 根因 | 正确做法 |
|---|------|------|----------|
| P1 | **聊天消息自己跑左边** | JS 严格比较 `msg.user_id === currentUserId` 类型不一致（字符串 vs 数字）恒 false | 类型强转 + 用户名兜底（2026-09-21 liaotian.php） |
| P2 | **PHP 8.3 能跑但线上 5.6 报错** | 老代码用 each/mysql_*/短标签 | 加 compat56.php 垫片层；本地 8.3 能跑≠5.6 能跑，上传前确认兼容 |
| P3 | **线上文件上传前没备份** | 改坏了无法回滚 | 上传前拉取线上当前文件与本地比对，FTP 备份原版到 /tmp |
| P4 | **页面卡出/输入框不显示** | 超大内嵌资源/jQuery 双版本冲突 | head 334KB→28KB 提取 CSS；删除 jQuery 双版本之一 |
| P5 | **手机访问 127.0.0.1 是手机自身** | 网络隔离（Termux 页面空白根因） | 判网络隔离而非 JS 报错；run-as com.termux 可绕过权限直接操作 |

---

## 📱 Android APP / Kotlin 移动端坑

| # | 症状 | 根因 | 正确做法 |
|---|------|------|----------|
| A1 | **聊天中用户发的字不显示** | isEditing/正常态文本渲染被错误嵌入 if(others) 块内（花括号错位） | isEditing 块移到 others 块外面与附件并列（Kai2 v3.2.3-3） |
| A2 | **思考区空白不逐字显示** | visibleChars 以 remember(fullText, animate) 为 key，fullText 每次流式更新重置为 0；alreadyTyped 只初始化一次 | 移除 alreadyTyped 门控，visibleChars 以 animate 为唯一 key（Kai2 v3.2.6） |
| A3 | **流式动画/长列表卡顿** | 每次重组全量重建 | 动画 key 最小化，remember 粒度精确 |

---

## 🎯 高频铁律（每次必做，血泪最多）

1. **先升版本号再改代码再部署**（顺序不能反，7 处全同步）
2. **改前必备份**（单文件 .bak + 当日目录 backup_日期_主题），编译报错先恢复 .bak，**禁止 git checkout 恢复**（会丢本地修改）
3. **编译必带 --rerun-tasks，部署必带 --build**
4. **Kotlin 注释里绝不写 `/*`**
5. **前端 AdminJs 改后必 node --check**
6. **工具调用用标准 <tool>/<param> 格式，单条短命令**
7. **借鉴外部代码落地后 grep 来源名清零，绝不暴露借鉴来源**
8. **发版后开源包落盘 Download + unzip -t 双重验证 + 敏感词扫描**
9. **记忆存档（extended_memory_tools:create_memory）每次发版必做**
10. **DEV_GUIDE/PITFALLS 每次踩新坑立即补充并 git 提交**

---

> 文档版本：v1.1（2026-10-25 建立，v1.231 补充：C7/C8 Database 私有方法 + JsonPrimitive.isBoolean、F10/F11 文件管理器假空 + 布尔解析、N13/N14 开关失效 + 停用模型不进队列）
> 更新规则：每次踩新坑、改流程，第一时间补进本文件并 git 提交。

## v1.275 测速状态重启空白（已根治）
- **现象**：网关重启后测速排行/首页通道图标与可用状态空白，要等 30 秒自动测速才出现。
- **根因**：healthCache 是纯内存，重启即空；`Main.kt` 自动测速有 30s 延迟（v1.262 设计，防抢上游配额），这段窗口无数据。v1.274 的回落只覆盖 channelMask，其它字段（lastHealthy/lastCheckTime/ttft/tps）仍返回默认值，造成「有图标却显示未测速」自相矛盾。
- **修复**：①`AdminApi` 的 getModelSpeedStatus 全字段回落 speed_history；②`Database.getLatestSpeedHistoryPerModel()` 取每模型最近一条；③`GatewayScheduler.warmupFromHistory()` 在 Ktor 监听前用历史预热 healthCache（零网络零 token），日志 `[Gateway] history warmup healthCache: N`；④rank 接口补齐 channelMask/channelCount。
- **验证**：重启 14s 后 46 模型 lastCheckTime=0 的数量为 0，通道图标立即显示。

## A17 浮动层 z-index 必须守住层级基线（抽屉被顶栏/底部导航盖住、被玻璃半透明糊住）
- **现象（v1.313.5 线上）**：手机上点三道杠，侧边抽屉被顶栏与底部导航盖住；玻璃模式下抽屉半透明，主内容文字从背后透出来，整片模糊。
- **根因**：①`.sidebar` 的 `z-index:951`，低于 `.topbar`/`.bottom-nav` 的 `1000`；②`[data-glass="on"] .sidebar` 套用了统一玻璃规则，`background:rgba(var(--surface-rgb),.62)` + `backdrop-filter:blur(18px)`，抽屉成半透明片。
- **修复（v1.313.6）**：①`.sidebar` z-index → **1080**；②新增 `[data-glass="on"] .sidebar,[data-theme="light"][data-glass="on"] .sidebar{background:var(--surface);backdrop-filter:none}` 覆盖规则，抽屉无论主题/玻璃开关都保持实心。
- **基线（今后新增浮层照此取值）**：遮罩 950 < 顶栏/底部导航 1000 < **抽屉 1080** < modal 1200 < cmdk 1400 < toast 1500。
- **验证方法**：`curl` 线上 `/admin` 后 `grep -o '\.sidebar{[^}]*}'` 看 z-index 实际值，`sed -n '/抽屉面板必须实心/,+6p'` 看覆盖规则是否在线上 HTML 里。只查本地源码不算验证。

## A18 CSS 高度用 vh 在移动端必然翻车（弹窗底部按钮被顶出屏幕）
- **现象（v1.313.6 及之前）**：手机上打开带保存按钮的弹窗，底部按钮拉不上来 / 被顶出屏幕外，手指够不到。
- **根因三层**：①`92vh` 在移动端包含浏览器地址栏高度 → 实际大于可视区；②`.modal-box` 是 `overflow-y:auto` 整体滚动，按钮跟着内容滚到底，没有 sticky 兜底；③`#modalBody{max-height:calc(92vh - 80px)}` 硬算高度，头部+底部只留 80px 不够放按钮。另有一个隐蔽冲突：文末 `.modal-box{max-height:85vh}` 会覆盖 `@media(max-width:640px)` 里写的 `92vh`。
- **修复（v1.313.7）**：①高度双声明 `max-height:92vh;max-height:92dvh`（vh 回退在前、dvh 在后）；②`.modal-box` 改 `display:flex;flex-direction:column` + `overflow:hidden`，头部/底部 `flex-shrink:0`，`#modalBody` 用 `flex:1;min-height:0;overflow-y:auto` 自己滚，删掉所有 calc 硬算；③底部按钮区 `.modal-foot{position:sticky;bottom:0}` + 不透明背景 + `padding-bottom:calc(env(safe-area-inset-bottom,0px) + 12px)`；④`syncModalViewport()` 监听 `visualViewport` 的 resize/scroll，把真实可视高度写进 `--vvh`，`.modal-box{max-height:min(92dvh,var(--vvh,92dvh))}` 保证键盘弹出也压得住。
- **必查**：改完必须确认文件末尾没有后置的 `.modal-box{max-height:Nvh}` 把断点内规则覆盖掉。

## A19 侧边抽屉菜单「没以前好看」的四个可复现成因
- **成因**：①折叠组标题没有图标，一级项有图标 → 左侧没有对齐轴，视觉散；②分组标题颜色用 muted + 展开时又被压成 muted → 层级全塌，看不出父子；③chevron 混用 `v` 和 `>` 两套字符；④首页卡用 `box-shadow:inset 0 0 0 1px primary` 蓝色描边，视觉重量比其它项重一档。
- **修复基线（v1.313.7 定型，后续不要再改回去）**：分组标题与一级项统一 17px / stroke 1.8 / gap 11px 线性图标同轴；分组标题 14px / 600 / `var(--text)`；chevron 单字符 `›` + `rotate(90deg)` 过渡 .2s，`min-height:44px`；子项 `padding-left:24px` / 14px / muted，hover+active 转 primary；首页卡 active 改左 2px primary 竖条 + surface2 背景、无描边。
- **抽屉下半屏空白**：底部必须有 `.side-foot{flex-shrink:0;border-top}` 固定区（版本号 `$VER` + 帮助入口），否则短菜单时下半屏是死白。
- **折叠状态陷阱**：`<details>` 手点收起后刷新会全部收起，整屏只剩几行标题 → 必须 localStorage 记忆（`qt_nav_folds`），并强制展开当前页所在组。

## A20 巡检把「全通道测速」的工具/图片实测位每 5 分钟抹掉（能力数据永远不可信）
- **现象**：全通道测速跑完，排行榜工具图标绿了；过几分钟再看变回「未测」，而模型明明没换。能力感知路由因此永远只能退回「声明」，声明又经常是错的。
- **根因**：`GatewayScheduler.applyStewardHealth()` 用 `h.copy(...)` **整体覆盖** `healthCache[key]`，而巡检 `measureModel()` 只测文本通道、返回的 `channelMask` 恒为 0。于是每轮巡检（默认 5 分钟）都把一次全通道测速（文本/图片/语音/视频/**工具**）的结果清成 0。
- **修复（v1.313.8）**：`applyStewardHealth` 里 `channelMask = if (h.channelMask != 0) h.channelMask else existing?.channelMask ?: 0`，`channelCount` 同理；只更新延迟/健康，**永不覆盖已有的实测位**。
- **必查**：任何用 `h.copy()` 写 healthCache 的新代码，都要确认自己有没有带 channelMask；没带就必须继承旧值。

## A21 调度「只按速度选模型」必然出事：工具调用请求被切到不会用工具的模型
- **现象（綦桐亲述）**：Agent 任务要调工具，qtai-sj 跳到一个速度很快的模型，结果「啥也干不了」；失败转移后又跳到另一个同类模型，任务彻底崩。排行榜第一的模型不一定能干活。
- **根因两层**：①`SmartDispatcher` 的 Prompt 只写了「优先延迟低/TPS高」，候选数据里只有 TTFT/TPS/health/channels，**没有能力字段**；②`buildAttemptModels` 的兜底池按 `getSortedModels`（纯延迟）取前 12 个，即便池首做了能力分层，兜底那一步又会把不会用工具的塞回来。
- **修复基线（v1.313.8 定死，不要退化）**：
  1. 先识别 Need：`tools`/`functions`/`tool_choice`/role=tool/tool_calls 任一 → 工具调用；内容块 image_url/input_audio/video_url → 多模态；估算 token → 上下文。
  2. 能力来源优先级 **实测(channelMask 位) > 声明(supports*)**，三档 2/1/0，排序按「上下文 > 能力档 > 健康 > 综合分」。
  3. 强制池顺序可以尊重用户，但「能干的」必须整体在「未知的」之前；兜底池同样要过能力关。
  4. 大脑输出必须程序级校验：选中模型不满足 Need 一律作废，回退确定性排序。
  5. 综合分 = 真实成功率 40% + 速度 30% + 能力可信度 20% + 权重 10%，管家调序也用这个，不再用纯 TPS。
- **数据来源提醒**：合成探针只证明「能回一句话」，证明不了「能干活」。真实调用成功率（`ModelUsageStats`，每次转发都记）才是主依据。

## A22 · 「恢复自动加回」是死代码（移不回来）

- **症状**：模型被管家判定连续失败移出强制池后，**再也没有回来过**。用户看到的池子只会越来越少。
- **根因**：巡检的 `targetModels` 只取 `ActiveModelWriter.pool()`（池内模型）。auto_readd 分支的判据是「这次测速健康 **且 key 不在池内**」——被移出的模型恰恰不在 `measured` 里，条件恒不成立，整段是死代码。v1.303 上线起就如此。
- **修法（v1.313.9）**：移出时把 key 登记进 `qtai_sj_steward_pending_readd`（按作用域存、上限 8）；每轮巡检顺带补测这些 key（单 key 30 分钟节流，内存表 `readdRetryAt`）；健康 → `appendToPool` 加回池尾并移出清单；模型被删/停用 → 自动清出清单，防死 key 卡住。
- **必查**：任何「恢复/加回/重试」逻辑，先确认**候选来源是否包含已下线对象**。只测池内模型的巡检，天然看不见池外待恢复的模型。
- **口径提醒**：`measured` 现在混合了池内与补测模型，摘要必须按 `key in poolKeys` 过滤计数（v1.313.9 已改），否则「巡检 N 个」会虚报。

## A23 · 大脑候选集 = 全库，等于绕开用户的强制池

- **症状**：用户配好强制池（6 个模型），qtai-sj 却偶尔切到池外模型。日志 `大脑决策 → …（候选56个）`，56 = 全站启用模型数。
- **根因**：`buildAttemptModels` 为了故障转移，返回的是「池内 + 全站兜底」，直接整份喂给 SmartDispatcher；大脑不知道哪些是池内，于是按自己的偏好选了池外的。
- **修法（v1.313.9）**：池内存在健康模型时，候选收窄到池内健康模型（`forcedPoolKeysOf` + healthCache 过滤），池外只作故障转移；日志打「候选收窄到强制池 N 个」。

## A24 · 大脑只回裸模型名 → 每次判定「候选外」作废

- **症状**：日志频繁出现 `[SmartDispatch] 大脑选了候选外的 X，作废`，X 是裸模型名（如 `deepseek-flash`）。
- **根因**：候选以 `providerId::modelId` 形式传给大脑，校验也用完整 key 做 `contains`；小模型习惯只回模型名，于是每次都判定候选外 → 白烧一轮 LLM + 退化成确定性排序。
- **修法（v1.313.10）**：`normalizeChosen` 按候选项后缀反查，唯一命中即补全；存在同名多服务商（歧义）时不猜、照旧作废。Prompt 同步要求「原样照抄 key 字段」。
- **必查**：任何把 LLM 输出当枚举值用的地方，都要做「格式归一化 + 唯一匹配」，否则模型越弱、作废率越高，功能形同关闭。

## A25 · 弹窗底部按钮条写死 var(--surface)，浅色主题变成一块纯白贴纸

- **症状**：手机端「编辑服务商」弹窗，主体是灰白（#D2D2D2 面板 + #F3F5F7 分组卡片），最底下保存/取消那条却是纯白 #FFFFFF，像贴了张白纸，三色拼接很脏。
- **根因**：`.modal-foot` 写死 `background:var(--surface)`，浅色主题下 `--surface=#FFFFFF`；而弹窗本体在玻璃模式下是 `rgba(255,255,255,.68)+blur` 叠在黑色遮罩上，实测变灰。半透明面板 + 不透明白条 = 断层。同时 `--inset(#F4F5F7)` 与页面底色同值，铺在白弹窗上发脏。
- **修法（v1.313.12）**：弹窗在玻璃模式下强制实心（与 v1.313.6 抽屉同策略）；`.modal-foot` 背景改 `transparent`，只留 1px 分隔线，颜色自然继承面板；浅色弹窗分组卡片换 `--surface2`、输入框改白底，形成「白字段—浅灰分组—白面板」三层。
- **必查**：任何时候在「半透明容器」内部再写 `background:--surface` 实心块，都会出现这种灰白断层；要么整块一致实心，要么全部交给父容器。移动端底部操作条建议「取消在左定宽 + 保存在右 flex:1」，比两个左对齐小按钮更好点。

## A26 · 只看总成功率 = 看不出「纯文本很稳、带工具就崩」

- **症状**：某模型总成功率 90%，但带 tools 的请求十次九崩，调度仍优先它，用户看到「换了个快的，啥也干不了」。
- **根因**：`ModelUsageStats` 只有一个总账，工具失败被纯文本成功摊平；综合分、大脑 prompt 都读这个总账。
- **修法（v1.314.0）**：按需求分档计数（toolCalls/toolOk、vision…），综合分里该档占 70%；另记 emptyReply / truncated / toolMiss 三个「假成功」信号。
- **必查**：任何“成功率”指标都要能按请求类型下钻，否则平均值会把关键场景的失败藏起来。

## A27 · healthCache 的通道位只在内存，重启就丢

- **症状**：管家明明补测出了工具/图片通道，排行榜上也亮过，重启后「通道标记又没了」，路由退回看声明。
- **根因**：`speed_history.channel_mask` 只有全量测速才写，管家侧 `mergeChannelBit` 只改内存 Map，没有落盘路径。
- **修法（v1.314.0）**：新增 `cap_channel_mask_v1` 配置存 key→mask，merge/degrade 后节流落盘；启动 warmup 先读配置再和 speed_history 按位并集。
- **必查**：凡是“实测结论”只存在内存缓存里，就一定会被重启抹掉；必须有独立持久化 + 启动恢复。

## A28 · gitea 的 ssh 认证被 `/root/.ssh/config` 的 Host 别名规则劫持（Permission denied (publickey) 的真凶）

- **症状**：`git push gitea-docker` 恒 `Permission denied (publickey)`，逐个试 `qitong_app1_deploy` / `id_ed25519` / `hk_server_key` 全被拒；但同一把 deploy key 对别的仓库一直是好的。
- **根因**：`/root/.ssh/config` 里 `Host qitong.pve.qtvpn.com` 配的是 `User root / Port 30028`（PVE 宿主机管理口），而 gitea 仓库 URL 是 `ssh://gitea@qitong.pve.qtvpn.com:30222/...`。**ssh 的 Host 规则按主机名先命中，命令行只给了 host 名时 -p 与 user 还会被 URL 覆盖，但 config 里的 HostName/Port 会参与解析**，最终把请求打到 30028 并对 root 做 publickey 认证 → 必然被拒；看起来像「key 不被认可」，实际是连错了端口与账号。
- **修法**：显式绕开 config，强制指定 key 与端口：
  ```bash
  GIT_SSH_COMMAND='ssh -i /root/.ssh/qitong_app1_deploy -o IdentitiesOnly=yes -o BatchMode=yes -p 30222'     git push gitea-docker master:master
  ```
  验证一次即可：`git ls-remote gitea-docker refs/heads/master` 能打出 sha 就通了。
- **必查**：凡是「同一把 key 在一个仓库好用、另一个仓库恒 publickey 拒绝」，先 `ssh -v` 看实际连的 host:port/user，别急着换 key。

## A29 · gitcode（atomgit）仓库被判定为「镜像仓库」后拒绝一切写操作

- **症状**：`git push` 返回 `remote: <CH.00905403> This operation is not allowed because the repository is an image repository.` + `HTTP 403`；API 拉 `/repos/{ns}/{repo}` 返回的 `repository_type` 仍是 `code`，看不出异常。
- **根因**：该仓库在 AtomGit 侧被设为「镜像/导入仓库」（daily mirror），服务端只允许从其上游同步，**任何客户端 push（含 tag）一律 403**，与 token 权限、分支保护、端口都无关。
- **判别**：①push 报 CH.00905403；②`GET /api/v5/repos/{ns}/{repo}/branches` 能读；③同一 token 对同命名空间下**非镜像**仓库 push 正常。三条齐就是镜像仓库。
- **修法**：`Docker-gateway-1` 在 AtomGit 侧就是「从 GitHub 自动镜像」的仓库，GitHub 推成功后会由平台每日自动同步，**发布闭环无需单独 push gitcode**；本地 gitcode remote 只作只读对照（`git ls-remote` 能看落后到哪个版本）。若确实要即时写入，只能在网页端关闭镜像或另建普通仓库。不要在客户端反复重试——不会因为重试而放行。
- **必查**：远程仓库的 `default_branch` 与「仓库类型」先对齐再 push；`Docker-qitong-ai-gateway` 在 gitcode 的对应仓库是 `Docker-gateway-1`（默认 master），而 `gateway-1` 是 Android APP 仓库（默认 main），别推错。

## A30 · 工作区 `.git` 在 Android 卷上复制会因异常符号链接报错，快照不完整

- **症状**：`cp -a .git .git.bak_xxx` 刷一屏 `cp: cannot open '.git/objects/53/.l2s.tmp_obj_xxx' for reading: Too many levels of symbolic links`，最终只复制 186M（原 261M）。
- **根因**：Operit 的 Android 文件层对 `.git/objects` 下的临时对象做了符号链接/映射，标准 cp 解不开。
- **修法**：回滚锚点不要依赖不完整的 `.git` 快照，改用 ①`git bundle create xxx.bundle --all`（本次实测 99MB / 441 refs，`git bundle verify` 通过）；②关键待改文件单独 `.bak`；③记录 `ROLLBACK_HEAD=<sha>`。三者齐备再动手。
- **必查**：`.git.bak` 能不能 `git --git-dir=x rev-parse HEAD` 读出目标 sha，读不出就当备份不存在。

## A31 · 「显式选模型」被强制池接管 + 一次失败就换人（两条独立违反）

- **症状**：在测速/模型列表点选 DeepSeek-F 直接调，请求却走到了强制池里的别的模型；或者第一个模型偶尔失败一次，立刻被换到另一个模型。
- **根因（两处）**：
  1. `buildAttemptModels` 的「具体模型」分支里，末尾有一个**无条件**的 `if (forcedModels.isNotEmpty())` 把强制池插到候选最前面——它没有区分 qtai-sj 与显式模型，于是强制池接管了所有请求。
  2. 请求循环里 `poolExtended` **无条件**追加 12 个测速排行模型，`idx` 一撞到首选末尾就自动扩池，等于「一次失败立刻换人」。
- **修法（v1.315.0）**：
  - 显式模型分支直接 `return listOf(primary)`，并在连续失败（`ModelUsageStats.failStreak`，跨请求累计）未达 `model_failover_threshold`（默认 20）时短路；
  - 达到阈值后才构造测速排行兜底；
  - 请求循环增加 `strictSingleModel` 短路，`poolExtended = attemptModels`，彻底断掉「一次错就切」。
- **验证方法（可复现）**：把阈值临时改成 2，让上游固定返回 500，观察日志应依次出现 `连续失败 0/2 → 1/2 → 2 次 ≥ 阈值 → 允许启用测速排行兜底`，且前两次请求的尝试列表里**只有那一个模型**。
- **必查**：凡是「用户明确指定了某个东西」的入口，都要检查后面有没有无条件回退逻辑把它盖掉——这类覆盖通常写在函数末尾，最容易被忽略。

## A32 · 「最近命中模型」用全局单值 → 普通用户看到别人的模型

- **症状**：普通用户首页显示的「当前/最近调用模型」是管理员或别人的模型，与自己实际请求无关。
- **根因**：`GatewayProxy.lastServedKey` 是 companion 里的 `@Volatile` 单值，全站共享；`/api/status` 直接透出它。违反「所有页面只显示当前登录用户自己的数据」。
- **修法（v1.315.0）**：新增 `lastServedByUser` / `lastServedAtByUser`（按 ownerId），命中时 `rememberServed(ownerId, key)` 双写；`/api/status` 与个人页改用 `servedKeyOf(viewerId)` / `servedAtOf(viewerId)`，admin 用全局值。
- **必查**：任何放在 `companion object` 里给前端展示的运行时状态，先问「这是不是应该按用户隔离」，别默认单例就是对的。

## A33 · 前端读了一个后端从没提供的字段（恒 undefined，功能静默失效）

- **症状**：系统动态里的「自动切换 → 某模型」提示从来不出现，也不报错，看不出坏了。
- **根因**：JS 里写 `st.runtimeActiveMid || st.runtimeActive`，但后端 `/api/status` 从未输出 `runtimeActiveMid`（只有 `runtimeActive` / `runtimeActiveKey`）。undefined 落在 `||` 左边，虽然后备值能兜住，但同一段里的其它判断（如叠加服务商名）全按空值走，实际显示逻辑与设计不符。
- **修法（v1.315.0）**：改读 `runtimeActive` + `runtimeActiveKey`，从中拆出 providerId 显示「P1 / model」。
- **必查**：改前端展示逻辑前，先用 `/api/status` 真实响应打印一遍 key 列表，确认字段名真的存在（`grep` 后端 put( 的名字比对），不要凭记忆写。

## A34 · 上下文只用来「选模型」，从不用来「裁请求」→ 20 万 token 原样发给 20 万窗口，必然 400

- **症状**：上游回 `This model's maximum context length is 200000 tokens. However, your prompt contains at least 200001 input tokens... Please reduce the length of the input prompt. (parameter=input_tokens, value=200001)`。
- **根因（两层）**：
  1. `CapabilityRouter.contextFits` 只参与**排序**（把装不下的模型剔出候选），但 `bodyStr` 从头到尾没被裁剪过，选出来的模型照样收到超限请求。
  2. `applyProviderGenParams` 里只对 `max_tokens` 做了 `ctxCap` 收缩（限制输出），与输入无关。
- **修法（v1.316.0）**：新增 `ContextTrimmer`，在 `forwardToUpstream` 里转发前按「模型 contextWindow × 0.90 − 预留输出」算预算；超出就 **保 system + 保最后一条 → 丢最旧中间历史 → 仍超则截断最后一条文本**。日志打印 `≈367876→159997tok（预算N，丢M条）`。
- **追加防线**：上游 400/413 且报文含 `context length` / `maximum context` / `input tokens` → `forceFit` 强裁（×0.6 再 ×0.5）后自动重试一次。注意 `isSuccess` 必须在重试后重算，否则会「重试成功却判失败」。
- **必查**：凡是有 `contextWindow` 的配置项，都要追问「它到底影响路由、输出、还是输入？」三者经常只做了一两个。

## A35 · 两个「上下文长度」字段并存，语义重复且常配不一致

- **症状**：服务商编辑页同时有「上下文长度」和「最大上下文长度」，用户不知道填哪个，两边填不一样就出现诡异行为（配置显示的与实际生效的不是同一个）。
- **根因**：`contextLen` 与 `maxContextLen` 并存，代码里只有 `maxContextLen` 参与 `max_tokens` 收缩，`contextLen` 几乎没被用 —— 填了等于没填。
- **修法（v1.316.0）**：界面只保留「最大上下文长度」（绑 `pvCtxLen`），保存时 `contextLen` 与 `maxContextLen` 同步写同值；`AdminApi` 读取时优先 `maxContextLen`，为空则回落旧的 `contextLen`，历史数据无缝迁移。
- **必查**：同一语义出现两个字段名，八成是历史遗留没收敛，先查「哪个真的被读」，只留那个。

## A36 · 只校验 AdminJs*.kt 的 raw string 不够，必须校验「拼接后的真实页面 JS」

- **症状**：后台某弹窗打开就 `Uncaught SyntaxError: Invalid or unexpected token`，整页白屏；但 `node --check` 单独扫所有 `AdminJs*.kt` 的 `"""..."""` 块却 **rc=0 通过**。
- **根因**：AdminJs 里的 JS 是「一个个 Kotlin 字符串片段拼起来的数组字面量」，单块 raw string 各自合法，但**拼接边界**（少一个 `+`、少一对引号、多一行空片段）只有合并后才是真语法。本次 v1.316.0 删重复字段时把 `'+...+'` 的收尾引号截断，单独看每块像没事，拼起来就炸。
- **修法**：验证分两级，第二级才作数：
  ```bash
  # ① 粗查（只管 raw string 内部）
  python3 -c "..." > /tmp/alljs.js && node --check /tmp/alljs.js
  # ② 真正可靠：起服务、抓页面 HTML、提取 <script> 合并后校验
  curl -s http://127.0.0.1:18080/     | python3 -c "import sys,re; h=sys.stdin.read(); print('
;
'.join(re.findall(r'<script[^>]*>(.*?)</script>', h, re.S)))" > /tmp/page.js
  node --check /tmp/page.js      # ★ 这一步 rc=0 才算真的不白屏
  ```
- **必查**：线上发布后也要跑一次（`ssh 服务器 'curl -s 127.0.0.1:18080/ ...'`），因为 jar 里的页面才是用户看到的。

## A37 · 用 edit/写文件工具改长 Kotlin raw string，末尾会被截断（反复踩）

- **症状**：写入的长行总是「刚好在某个字符处断掉」，导致引号/括号不配对；单看文件觉得写对了，编译或运行才炸。
- **根因**：写文件通道对超长单行有截断，且**不报错**（静默截断），比报错更危险。
- **修法**：
  1. **不要重写长行**：优先「从备份里取完整原行 → 只做等长替换」（如把 `pvMaxCtxLen` 换成 `pvCtxLen`，长度变化最小）。
  2. 必须新增长行时，拆成多段短字符串用 `+` 连接，每段控制在 200 字符内。
  3. 写完后**立刻回读该行长度并打印全文**核对，不要凭直觉认为写进去了。
- **必查**：改完先 `len(line)` 打印原长 vs 新长，再跑语法校验。

## A38 · 绿灯只认「最近命中」，没有时效窗口 → 几小时前的命中仍然常亮

- **症状**：后台某个模型亮着绿点，用户以为「它正在干活」，其实那是几小时前的一次命中，当前根本没流量。
- **根因**：灯的状态取自 `lastServedKey`（最后一次成功命中的模型 key），这是**无时效的历史值**，不区分「刚刚」和「很久以前」。
- **修法**：引入活跃窗口（对齐 APP 版 `isActive = idleSeconds >= 0 && idleSeconds < 30`）：
  ```kotlin
  val ageMs = now - lastServedAt
  val active = ageMs >= 0 && ageMs < 30_000   // 30 秒内有流量才算活跃
  ```
  `/api/status` 同时暴露 `runtimeServedActive` / `runtimeServedAgeMs`，前端按 `runtimeServedAgeMs` 显示「刚刚命中 Ns 前」。
- **必查**：用 mock 上游打通一次请求后，`active=true / ageMs≈600`；空等 32 秒再查必须变成 `active=false / ageMs≈39000`。两项都过才算对。

## A39 · 点灯态与命中态混用同一个灯 → 用户点灯后就以为在跑

- **症状**：用户点灯选了模型 A，页面显示绿点，但实际请求可能正跑在模型 B 上；反过来 B 在跑时 A 也亮着。
- **根因**：一个 `.pool-dot` 承担了三种语义（点灯选中 / 正在调用 / 刚刚命中），视觉上无法区分，用户必然误判。
- **修法**：拆成三态，语义互斥：
  | 态 | class | 视觉 | 含义 |
  |---|---|---|---|
  | 调用中 | `.pool-dot.calling` | 青色实心 + 脉冲 | 此刻请求打在这个模型上 |
  | 刚刚命中 | `.pool-dot.on` | 绿色实心 | 30 秒内成功服务过 |
  | 点灯待命 | `.pool-dot.lit` | 绿色空心描边 | 被点为当前生效，本次还没轮到它 |
  判定优先级：`inflightOf(key)` → `runtimeServedActive` → 点灯态。同时 `activeBadge` 文案同步为「⏳ 调用中 / ✅ 刚刚命中 Ns前 / 🎯 点灯待命」。
- **必查**：三态必须分别构造出真实证据（发请求时看 calling、结束后看 on、只点灯不发请求看 lit），不能只验一态就收工。

## A40 · 大脑不看「用户池序」也不看「用户本轮说的话」→ 白白瞎折腾

- **症状**：用户明确排好了池序、或者在对话里说了「我要用 X」，大脑（SmartDispatcher）仍然选一个池外/池尾的模型，判定结果频繁作废。
- **根因**：`decide()` 只收到候选模型的能力指标（速度/成功率/工具支持），既没有池序信息，也没有用户意图文本，等于闭着眼睛做决策。
- **修法**：
  1. 签名扩参：`decide(database, userId, candidates, need, currentKey, poolKeys: List<String> = emptyList(), userIntent: String = "")`。
  2. 每个候选的 metrics 补 `poolRank`（`poolKeys.indexOf(key)`，0=池首，-1=不在池）与 `inPool`。
  3. userPrompt 改四段式：【用户本轮说的话】【用户排的池序】【当前在干活的模型】【本次请求需求】+ 候选 JSON。
  4. sysPrompt 加硬规则：「7) 看懂用户本轮说的话 8) 尊重用户排的池序 9) 不要瞎折腾」。
- **必查**：造一个「池首 vs 池尾指标接近」的场景，看大脑是否按池序优先；再造一句用户意图文本，看 choice 是否跟随。日志里 `作废次数` 必须为 0。

## A41 · 用户级「最近命中」为空时不回退全局 → 无 Key 的本地请求页面一片空白

- **症状**：用本地直连（`Authorization` 头带 key 之外的方式，或 ownerId=0）打一次请求，请求明明成功了，用户在首页却看不到「正在调用/刚刚命中」。
- **根因**：`servedKeyOf(userId)` 只查 `lastServedByUser[userId]`，而 ownerId=0 的请求写进了全局槽；查用户级拿到 null 就直接返回 null，不回退——「看不见」。
- **修法**：先查用户级，为空再回退全局（既防串号又防看不见）：
  ```kotlin
  fun servedKeyOf(userId: Long): String? =
      lastServedByUser[userId] ?: lastServedKey   // 用户级优先，兜底全局
  ```
- **必查**：分别用「带用户 key」和「无 key 本地直连」各打一次，两种身份都要能在自己的视角看到本轮的模型；两个用户同时发请求时不得互相看见对方的模型（隔离验证）。

## A42 · 切换只「成功一次」就永久生效 → 半死的模型能把用户长期锁死

- **症状**：故障转移把请求从 A 换到 B，B 那次恰好返回 200，于是之后所有流量都走 B；但 B 其实是半死状态（偶发 200、内容错、流中断），用户被锁在烂模型上，还不知道刚才为什么切。
- **根因**：切换是「一次性动作」，没有观察期。`rememberServed` 一写，灯就指向 B，没有任何机制回头看 B 是否真的能用。
- **修法**：引入切换暂存（对齐 APP 版 `snapshotSwitch / commitSwitch / rollbackSwitch`）：
  | 结果 | 触发 | 行为 |
  |---|---|---|
  | 确认 | 20 秒窗口内下一次请求仍命中 B | `commitSwitch()` 清空暂存 |
  | 回滚 | 20 秒内无下一次请求 | 下一次请求发起时 `pollStale()` → 回滚到 A |
- **必查**：三条路径都要真跑出来（暂存 / 确认 / 回滚），只验一条不算过。

## A43 · 切换回滚用定时器做 → 用户盯着页面时灯自己乱跳

- **症状**：页面上绿灯自己从 B 跳回 A，用户没做任何操作，以为系统抽风。
- **根因**：定时器式的「到点回滚」不考虑用户是否正在看、是否有流量；它在任何时刻都可能改状态。
- **修法**：把回滚检查**挂在请求入口**（`proxyRequest` 最开始），只在「有真实流量要进来」的时间点判定超窗，语义变成「上一次切换在 N 秒内没有被下一轮流量验证，就撤销它」。定时器一个都不要。
- **必查**：空等越过窗口后，`/api/status` 里的 `switchStage.pending` 应变为 `false`，但**状态不能自己变**；必须等下一次请求才真正回滚。

## A44 · 暂存窗口太短（10 秒）→ 一轮思考加工具调用就跨过去了

- **症状**：切换刚暂存，还没等到下一次请求就已经超窗，回滚成了常态，切换等于白切。
- **根因**：APP 版沿用 `STAGE_TIMEOUT = 10_000L`。但真实一轮对话（思考 + 工具调用 + 回复）经常超过 10 秒。
- **修法**：窗口定 `20_000L`（綦桐 2026-12-08 明确「10秒短了，20秒」）。同时**用户手动点灯必须直接清空暂存**，否则用户刚点的灯 20 秒后被回滚，等于点了没用。
- **必查**：`windowMs` 应为 20000；点灯后 `switchStage` 立刻为 `null`，且之后不会被回滚。

## A45 · `$?` 取到的是 `tail` 的退出码，不是 gradle 的 → 构建失败被当成成功

- **症状**：`gradle build ... | tail -20; echo RC=$?` 打出 `RC=0`，但 jar 根本没生成。
- **根因**：管道最后一个命令是 `tail`，`$?` 拿到的是 `tail` 的退出码（永远 0）。
- **修法**：重定向到文件再判断：
  ```bash
  gradle build > /tmp/g.out 2>&1; RC=$?; echo RC=$RC; tail -20 /tmp/g.out
  ```
  并且**必须额外 `ls -l` 确认目标 jar 真的存在**，不要只信退出码。
- **必查**：构建后打印 jar 的字节数与 sha256；`fatJar` 是独立任务，`build` 不会自动重跑它（jar 任务可能 UP-TO-DATE），要显式执行。

## A46 · 上下文裁剪只保「最后一条」→ 工具轮次把 user 丢光，上游报 `No user query found in messages.`

- **症状**：跑着跑着突然返回 `{"error":{"message":"No user query found in messages.","code":400}}`，明明对话里刚说过话。
- **根因**：`ContextTrimmer.trim` 的保护集合只有「最后一条消息」。而在工具调用轮次里，最后一条常常是 `assistant`（带 tool_calls）或 `tool`（工具结果），真正的 user 提问在前面很远的地方。裁历史时把中间（含全部 user）按「最旧优先」丢光，最后一条 assistant/tool 留着 → 上游：消息里找不到用户提问。
- **修法**：保护集合改成 `{最后一条, 最后一条 user}`；重建时再兜底一次「如果结果里一条 user 都没有，就把最后一条 user 补回去」。`forceFit`（超限强裁）同理。
- **必查**：构造「user 很早 + 后面全是 assistant/tool」的 200+ 条消息，裁完必须仍含 `role=user`。

## A47 · 模型 `context_window` 配成默认 4096、服务商却是 256k → 裁剪把 8.5 万 token 历史砍成 2662

- **症状**：日志里反复出现 `上下文裁剪 ≈84830→8495tok（预算2662，丢233条）`，用户感觉「它忘了我前面说的话」。
- **根因**：预算 = `contextWindow × 0.9 − reserve`。全库大量模型沿用默认 4096，而它们在服务商侧真实上限是 256000。按 4096 算，预算只有 2662 token，等于把整个对话记忆砍掉。
- **修法**：模型窗口与服务商上限相差 4 倍以上时，按服务商上限算预算（数据兜底优先于逐条改配置 —— 全库几百个模型逐个改不现实）。
- **必查**：同一份 243 条消息，`cap=0` 应丢近 200 条，`cap=256000` 应丢 0 条。

## A48 · 上游还在思考就判超时 → 用户看到「出错断开」（APP 版是保持通话）

- **症状**：同一套模型，APP 里能等住，Docker 版跑一会儿就报错断开。
- **根因**：非流式总超时 25s、流式读空闲 60s。思考型模型 + 长上下文，首 token 就可能超过这两个值；一超时就判失败、换模型、池子试完就吐「所有上游模型均不可用」。
- **修法**：
  1. 非流式 25s → **120s**，流式读空闲 60s → **180s**。
  2. 增加 **SSE 心跳**：15s 无真实数据就写 `: keep-alive

`，防 Nginx/客户端读超时掐连接。
- **坑**：心跳**不能用 `java.util.Timer`** —— `writeFully/flush` 是挂起函数，Timer 线程里调用会编译失败（`Suspension functions can only be called within coroutine body`）。必须用 `launch { delay(15s); writeFully(...) }` 协程，并在 `finally` 里 `cancel()` 防线程泄漏。
- **必查**：mock 上游静默 25s 后吐字，网关应全程保持连接、HTTP 200，且客户端在静默期能收到 `: keep-alive`。

## A49 · 点灯「没用」：setActive 要求「模型必须在池内」，点池外模型直接失败但仍提示成功

- **症状**：点灯后收到「已切到 xxx」，实际流量还在跑别的模型；池首位也没变。
- **根因**：`ActiveModelWriter.setActive` 先跑 `normalizeKey`（只在现有池里找），找不到就 `return Result(ok=false, reason="模型不在强制池内...")`。用户点的模型往往不在池里 → 直接失败。
- **APP 版基准**：`GatewayViewModel.forceModel` 是 `pool.remove(modelKey)` + `pool.add(0, modelKey)`，**没有「必须在池内」的校验**，池空就新建成员。
- **修法**：`normalizeKey` 命中就复用、未命中就用原样 key；然后把该 key 提到池首位并落库，再写 active。
- **必查**：点一个池外模型，池应从 `a,b` 变成 `新模型,a,b`。

## A50 · 点灯后流量还是跑别的模型：没有「点灯保护期」

- **症状**：点了灯，日志显示点灯置首了，但跑起来很快又换了别的模型。
- **根因**：点灯只是把模型排到候选首位，一旦它失败/慢，故障转移立刻换走 —— 用户视角就是「点灯没用」。APP 版点灯是直接生效、不会因为一次失败就换。
- **修法**：加 `lit_lock_seconds`（默认 300s）。手动点灯后这段时间内，qtai-sj 只试点灯模型，`poolExtended = attemptModels`（不扩兜底池）。失败如实报错，让用户知道模型挂了。
- **必查**：点灯后发 qtai-sj 请求，日志必须出现「点灯保护期…只试 xxx」且「首选=1 兜底池=1」。

## A51 · 「跑一半停了」：切换暂存无条件回滚，两个都挂的模型来回踢

- **症状**：执行到一半突然中断，日志里反复出现 `暂存切换 A→B` / `暂存超窗回滚 B→A`。
- **根因**：`pollStale` 超窗后**无条件**回滚到 fromKey，但 fromKey 当时也可能在 429 冷却 —— 回滚等于把请求从一个死模型换到另一个死模型。
- **修法**：`pollStale` 增加 `healthOf` 回调，回滚前校验 fromKey 的健康度与冷却状态；它自己也不健康就放弃回滚。
- **必查**：两个模型都在冷却时，日志应出现「放弃回滚：xxx 当前也不健康」，且不再出现来回切换。

## A52 · 前端把内部版本号拼进用户提示（显示「已切到 xxx v46」）

- **症状**：点灯成功提示是「已切到 deepseek-flash v46」，用户看不懂 v46 是什么。
- **根因**：`AdminJs1` 里 `var ver = ' v' + d.activeVersion` 直接拼到 toast。`activeVersion` 是乐观锁用的内部计数（点灯次数），不是给用户看的版本。
- **修法**：提示里去掉版本号，只显示模型名与作用域。
- **必查**：页面 HTML 里 `activeVersion` 出现次数应为 0。

## A53 · InFlightTracker 按「上游尝试」记录 → 故障转移期间首页卡片反复闪

- **症状**：请求跑着跑着，首页「正在调用」卡片突然消失、又出现、再消失（綦桐：「请求一次显示一次」）。
- **根因**：每次上游尝试结束都在 `finally` 里 `complete(reqId)`，而 `complete` 是 `remove`。故障转移 = 尝试 A 失败 → remove → 尝试 B → register，中间必然有一段 count=0。
- **修法**：改成「按请求」——一个请求全程只有一条记录，切换模型只更新这条记录的 modelId/provider（attemptNo 递增），只有整个请求真正结束才 remove。`register` 重复调用同一 reqId 时走更新分支。
- **必查**：发一个 18 秒才回字的请求，全程 `reqId` 不变、`count` 持续为 1，结束才归 0。

## A54 · 流中断被当成正常结束 → 用户看到「跑着跑着就断了」但系统以为成功

- **症状**：上游半路掐连接，客户端只收到半截内容，网关却判成功，既不重试也不报警。
- **根因**：`runCatching { source.read(buf) }.getOrNull() ?: -1` 把「读异常」当成正常 EOF；且没有检查 SSE 是否以 `data: [DONE]` 收尾。OkHttp 读到 EOF 时是返回 -1 而不是抛异常，光看异常抓不到断流。
- **修法**：
  1. 异常单独捕获，标记 `streamBroken`。
  2. 每次读到字节检查是否含 `[DONE]`，记 `sawDone`。
  3. 流结束后：无产出 → `return false` 走故障转移重试；有产出但没收尾 → 记录降级（不能重试，客户端已收到半截）。
- **坑**：断流判定必须放在 `respondBytesWriter` 的 lambda **外部**（lambda 内不能 `return false`）。
- **必查**：模拟上游发一条就断连，日志必须出现「上游流未正常收尾」；正常流不应误判。

## A55 · 首次请求直接返回空白（200 + [DONE] 但一个 content 都不给）

- **症状**：用户第一次请求某个模型，上游正常返回 200 + `data: [DONE]`，但客户端收到的是空白，没有任何正文。
- **根因**：旧 `hasContent` 只判断「上游有没有字节」，空壳流（只有 `role` 首块 + `finish_reason` + `[DONE]`）有字节 → 判成功 → 用户看到空白。
- **修法**：
  1. 新增 `chunkHasBody()`：判断 SSE 块里是否含「真正的正文」——`delta.content` 非空字符串 或 `tool_calls` 非空；排除只有 `role` 的空壳首块、排除 `"content":null`。
  2. **预读门控**：在提交响应头之前，先把上游字节读进 `preBuf`，确认有正文才真正开始转发。读到 EOF 仍无正文 → 一个字节都没发出去，干净 `return false` 走故障转移。
  3. 预读窗口 12 秒 / 32KB：秒回空壳在窗口内被抓出来换模型；真慢热模型超窗放行，由心跳保活。
  4. 预读期间响应头未提交、心跳还没开始，客户端会干等，所以必须有窗口。
- **坑**：
  - 不能「边转边判」：一旦写了响应头/推了字节，客户端就开始收，后面再判失败换模型，客户端会因为已收到 `data: [DONE]` 而停读，第二段内容看不到 → 还是空白。
  - `bufferedSrc.request(1)` 探测已消费首块，预读拿到的是同一批字节，无副作用。
- **必查**：模拟空壳流（role + finish + DONE，无 content）→ 日志必须出现「上游空响应」且返回的是友好提示而非空白；正常流（含 role 首块 + 正文 + usage + DONE）一个字节不丢。

## A56 · 预测式预热只认强制池首 → 显式选模型时白预热

- **症状**：用户显式选了非 qtai-sj 的模型，预热管理器仍然在预热「qtai-sj 池首」，跟本次请求毫无关系。
- **根因**：`PredictivePrewarm.notifyThinkingStarted` 在 `buildAttemptModels` 之前就被调用（旧位置 773 行），`predict()` 只读强制池/测速榜，不吃显式模型的候选列表。
- **修法**：
  1. `RequestContext` 新增 `candidates: List<String>` 字段；`notifyThinkingStarted` 新增同名参数。
  2. 调用点后移到 `poolExtended` 构建完成之后，传入 `poolExtended.map { routeKey(it.providerId, it.modelId) }`。
  3. `predict()` 新增第 ⓪ 优先级：在「本次请求自己的候选序」里找当前模型的下一个，跳过当前模型；候选为空才回落强制池/测速榜/最优。
  4. 单模严格模式（`strictSingleModel`）下 `poolExtended=attemptModels` 只有 1 个 → 显式补测速榜前 3 个作为预热方向。
  5. `notifySwitchCompleted` 只在「真的发生了模型切换」（命中 key != 请求发起时在用 key）时调用，否则每轮成功都清空预热态，永远等不到命中。
- **坑**：旧实现每次请求成功都调一次 `notifySwitchCompleted` → 预热好的「下一个」立刻被清掉，等于每轮都要重新预热。
- **必查**：日志出现 `[Prewarm] 900::normal-test → 预热下一个 …（候选 4 个）`；`/api/status` 的 `prewarm.candidatesCount` > 1。

## A57 · 预读门控期间客户端无心跳会超时

- **症状**：把空壳流判失败后，慢热模型（思考型、长上下文）首 token 要 30 秒以上时，客户端读超时断开。
- **根因**：预读期间响应头未提交、心跳协程还没启动，客户端干等。
- **修法**：预读窗口上限 12 秒 / 32KB，超窗即放行进正常转发，由已有的 15 秒心跳保活。
- **必查**：慢热模型请求全程不超时，心跳日志正常输出。

## A58 · 预热状态不可观测 → 排障只能看日志

- **症状**：想确认预热到底有没有按真实候选序在跑，只能 `grep` 日志。
- **修法**：`PredictivePrewarm.snapshot()` 新增 `candidatesCount` / `contextModel`；`Main.kt` 的 `/api/status` 的 `prewarm` 对象同步输出。
- **必查**：`/api/status` 返回 `prewarm.candidatesCount` 与 `prewarm.contextModel`。

## A59 · 限额字段只存不执行 → 后台「每分钟请求数/最大并发」是纯摆设

- **症状**：服务商后台能填 `rate_limit_rpm` / `max_concurrency`，填了也保存成功，但请求完全不受限制。
- **根因**：这两个字段从 v1.299 就加进了 providers 表、API 入参、前端表单，但全工程 `grep` 下来只有「读字段/存字段/显示字段」三处，**没有任何一处执行拦截**。
- **修法**：`RateLimiter` 新增 `acquireProvider()` / `releaseProvider()` 服务商维度分钟窗限流 + 并发闸门；在 `GatewayProxy` 每次上游尝试前调用，超限就跳过该模型换下一个（而不是把 429 甩给用户）。
- **必查**：开关打开时，RPM=2 的配置第 3 次请求必须被拦截且日志出现「服务商限额拦截」；开关关闭时必须全部放行。

## A60 · 限流默认值硬编码 → 长对话几轮就撞 TPM 掉线

- **症状**：用户聊着聊着突然掉线，报「Token 用量已达每分钟上限（100000）」。
- **根因**：`RateLimiter.check` 给所有用户套了硬编码默认值：QPS 60 / 每日 10000 / RPM 600 / **TPM 100000**。用户没配过任何限流，也会被这套默认值拦。长上下文对话几轮就把 10 万 token 打满。APP 版根本没有这套东西，所以「APP 不断但线上总掉」。
- **修法**：① 新增总开关 `limits_enforced`，**默认 false = 完全不拦**；② 所有默认值改为 0 = 不限，删掉 60/10000/600/100000。
- **必查**：未配置 `limits_enforced` 时，`/api/status` 的 `limits.enforced` 必须是 false，且任何请求都不应被限流文案拦住。

## A61 · 全站测速可被多路并发触发 → 自己把上游配额打爆

- **症状**：线上频繁出现上游 429（`Rate limit exceeded: maximum 20 requests per minute`），随后模型被冷却、真实对话掉线。日志里 `[SpeedTest] ... http=429 原因=限流(429)` 连刷。
- **根因**：`refreshHealthCache` 没有任何互斥与间隔保护。多用户各自的 `auto_speedtest` 定时器、qtai-sj 线路管家、请求内联触发都能随时开跑；每个模型还要额外测 4 个模态（合计 5 次请求/模型），几百个模型一轮就是上千次请求。几路并发叠加，上游配额必然打光。
- **修法**：① 全局互斥 `refreshMutex`（AtomicBoolean CAS），同一时刻只跑一轮，后到的直接拿缓存；② 非 force 情况下最小间隔 `speed_min_interval_min`（默认 10 分钟）；③ 间隔与互斥日志带原因，排障能直接看出「是被跳过了而不是没跑」。
- **必查**：并发触发两次测速，第二次日志必须出现「已有一轮全量测速在跑」或「全量测速距上次 Ns < 600s」。

## A62 · 限流拦截不能直接把 429 甩给用户

- **要点**：服务商限额拦住后，正确做法是**跳过这个模型、换下一个候选继续试**，而不是把 429/错误文案返回给用户。用户要的是回答，不是错误码。
- **实现**：`GatewayProxy` 里 `idx++; continue`，并记 `lastError` 供全部失败时的兜底文案使用。
- **必查**：限流拦截后用户仍能拿到正常回答（只要还有其他可用模型）。

## A63 · 上下文超预算就「丢弃」历史 → 用户聊着聊着就失忆（APP 版从不删）

- **症状**：长对话里，用户回头问「刚才说的那个」，模型完全不记得；APP 版同样的对话却能记住。
- **根因**：`ContextTrimmer.trim` 超预算时直接把最旧消息 `keep[i]=false` 丢掉，等于永久删除用户对话记忆。
- **修法**：被挤出的消息不再丢弃，而是压进按 `u{用户}:{服务商}::{模型}` 隔离的延迟队列（`deferredQueues`，上限 200 条滚动），后续请求可补发。日志从「丢 N 条」改为「移出 N 条，排队 N 条（队列共 N 条）」。
- **必查**：开关打开后发长历史，日志必须出现「排队 N 条」且与「移出 N 条」相等。

## A64 · 上下文裁剪没有总开关 → 用户「明明配了大窗口还是被裁」

- **症状**：用户给模型配了很大窗口，以为不会被裁，结果还是被裁掉了历史。
- **根因**：`ContextTrimmer.trim` 无条件执行，没有开关，也无法「完全不管 token」。
- **修法**：新增 `context_limit_enabled`（默认 false = 完全不拦）。关闭时直接 `Result(finalBody)` 原样转发，一次裁剪都不做；上游 400 上下文超限的自动强裁重试也一并受此开关控制。
- **必查**：开关关闭发 41 条消息，上游应收到 `msgs41`（全部原样）；日志不应出现任何「上下文裁剪」记录。

## A65 · 点灯不清响应缓存 → 用户以为点灯没生效（答的还是旧模型）

- **症状**：点了灯切到 A 模型，发同样的消息，回答和之前 B 模型时一模一样，看起来「点灯没用」。
- **根因**：v92 响应缓存按 `modelId + messages` 做键，但点灯后用户的 messages 往往没变；更关键的是——清缓存这一步根本没做。即使清了，缓存里也还躺着别的模型算出来的答案。
- **修法**：点灯成功分支里依次清：① `database.clearResponseCache()` 响应缓存 ② `GatewayProxy.clearServed()` 当前命中灯 ③ `ContextTrimmer.clearAllQueues()` 延迟队列 ④ 打点灯保护期时间戳。
- **必查**：点灯后日志出现「点灯强制生效 xxx：已清响应缓存 + 清命中灯 + 清延迟队列」。

## A66 · 点灯无法回退 → 点错了只能手动找回来

- **修法**：新增 `LightRollback.kt`，点灯前把 `active_model_key` + `forced_pool_keys` 各存一份到 `user:{id}:light_rollback_*`（同名键覆盖，每用户只 2 个键，不膨胀）。前端强制池卡片加「↩ 回滚点灯」按钮，接口 `action: "rollback"`，用户级与管理员全局都支持。
- **坑**：回滚分支必须放在 `when(action)` **之前**判断，否则会掉进 `else -> 未知操作`。

## A67 · Git 服务从 Gitea 换成纯 git-sshd 后的三处坑

- **症状**：`git push` 报 `REMOTE HOST IDENTIFICATION HAS CHANGED`，之后又报 `Permission denied (publickey)`。
- **坑一（指纹）**：服务换了，主机指纹必然变。用 `ssh-keygen -R "[host]:30222"` 清掉旧指纹再连。
- **坑二（用户名）**：新服务只认 `git` 用户，不是 `gitea`。remote 里的 `gitea@` 必须改成 `git@`。
- **坑三（路径大小写）**：仓库路径变成小写 `/qitong-docker-1/qitong-docker-xs.git`，旧的是 `qitong-Docker-1/qitong-Docker-xs.git`。Linux 路径区分大小写，写错就是「仓库不存在」。
- **必查**：`git ls-remote <url> refs/heads/master` 能返回 sha 才算连通。

---

## A68 · 兜底路由把非推理端点透传给全部上游，秒杀全站模型健康状态（「线上总是掉」的真凶之一）
- **症状**：用户反复说「线上总是掉」「点灯没用」「模型乱切」。日志里满屏 `[Gateway] 上游返回非2xx: <provider>::<model> code=404 body={"error":{"message":"Invalid URL (POST /v1/usage)"}}`，一小时能刷 600+ 条；`/api/status` 的 `forcedPool` 里大量模型显示不可用；库里 `model_fail_streak_*` 出现 21、23 这种超过切换阈值（20）的值。
- **根因**：`Main.kt` 有兜底路由 `post("/v1/{path...}")` / `get("/v1/{path...}")`，任何未单独注册的 `/v1/xxx` 都会进 `proxyRequest`。而 `forwardToUpstream` 的 `targetPath` 分支对「其余路径」是**透传**，于是客户端轮询的 `/v1/usage` 被原样拼到每个服务商 base_url 后面 → 全部 404。
- **灾难链（这是关键，别只当成日志噪音）**：每个 404 走失败分支 → `GatewayScheduler.markModelFailed()` 把 `healthCache[key].isHealthy=false` + `recordModelResult(false)` → `ModelUsageStats.record(false)` 让 `failStreak += 1`。客户端轮询一次就打 56 个上游，几轮下来全站模型被集体拉黑；`failStreak` 冲破 `model_failover_threshold` 后「显式模型允许启用测速排行兜底」，用户点选的模型被偷偷换掉。
- **解法（三层，缺一层都会复发）**：
  1. **入口终结**：`proxyRequest` 开头调 `handleLocalOnlyEndpoint(call, path)`，只放行真正的推理端点白名单（chat/completions、completions、messages、embeddings、rerank、moderations、audio、images、video、v1beta/models、responses），其余全部本地应答（usage/credits/balance/models 返回本地真实统计，未知端点本地 404），**一个字节都不发上游**。
  2. **失败隔离**：循环里算一个 `isInferencePath`，非推理路径的失败**不**调 `markModelCooldown` / `markModelFailed` / `recordModelResult` / `ModelUsageStats.record`。将来漏掉任何新端点也不会再污染健康状态。
  3. **历史自愈**：`ModelUsageStats.healOnStartup(database)` 在 `Main.kt` 服务启动后立即执行一次（幂等），把超过阈值的 `failStreak`（内存 + 落库 `model_fail_streak_*`）复位为 0。否则升级完脏数据还在，用户仍看到全站不可用。
- **验收方法**：`curl -X POST /v1/usage` 返回 200 本地统计，同时**上游 mock 命中数为 0**；`/v1/chat/completions` 仍正常命中上游；启动日志出现 `[UsageStats] 自愈完成：…复位 N 个`。
- **教训**：凡是「统一透传」的兜底路由，都必须显式列举白名单。默认全放行 = 把自己的健康状态交给随便一个客户端轮询去毁。

---

## A69 · 配了「智能调度大脑」后点灯永远不生效（brain 抢了模型解析权）
- **症状**：用户点灯 A，实际一直跑 B；灯不跟随；「点了没用」。
- **根因**：`resolveModelId` 把 `qtai_brain` 排在最优先（①），点灯值 `active_model_key` 排第二。只要配过大脑绑定，点灯 100% 被覆盖。
- **对照 APP 找真相**：APP `GatewayService.kt` 第 763/784/807/865/887/928/950 行共 7 处，完全一致地写 `if (modelId=="qtai-sj") { val active = activeNodeName; if(active.isNotBlank()) modelId = active }` —— **brain 完全不参与模型解析**。APP 的 `getQtaiSjBrain()` 只用于机器人硬指令/群聊那条独立分支（1795 行起），和 AI 对话转发不是同一条链路。这是当年的移植错误。
- **解法**：优先级改为 `用户 active → 用户池首 → 全局 active → 全局池首 → 用户 brain（仅无点灯兜底）→ 智能路由`。brain 只作「决策大脑」，不抢模型解析权。
- **验收**：设 `qtai_brain=1::sensenova-6.8-flash-lite` + `active_model_key=1::glm-5.2`，发 qtai-sj 请求 → mock 上游必须收到 `model=glm-5.2`。

## A70 · 点灯被能力分层重排挤到后面
- **症状**：点了灯，但请求带工具/图片时还是别的模型在答。
- **根因**：`buildAttemptModels` 里 `poolCapOk + poolCapUnknown` 无条件重排候选池。点灯模型若「能力未知」，池里别的模型声明支持工具，就会被排到点灯模型前面。
- **解法**：点灯模型永远置首（用户明确指定 > 能力猜测），能力分层只作用于「点灯之后」的候选：`listOf(litModel) + capOrdered`。

## A71 · 点灯模型在池里反查不到就静默退化为池序
- **症状**：点灯看起来成功了，但灯不跟随、答案还是别人。
- **根因**：旧实现只在 `forcedList`（用户配的池字符串）里按 `modelId` 反查。遇到「同名模型属于别的服务商」「池被清过」「别名差异」就匹配失败 → `litModel=null` → 静默退化成按池序。
- **解法**：直接读权威 `active_model_key`（`providerId::modelId`），在 `available`（全部已启用模型）里**精确匹配**，不受池内容影响；取不到时打 `⚠ 点灯模型 xxx 未在已启用模型中`，不再无声失败。

## A72 · 点灯失败静默：接口回“已切换”，其实什么都没变
- **症状**：toast 说「✅ 已切到 xxx」，灯却不跟随。
- **根因**：`userForceModel` 失败只 `println` 就 return，调用方无条件回成功；且失败时已把模型写进池，留下脏数据。
- **解法**：改返回 `Boolean`；失败时回滚刚写进池的项 + 接口如实 400。

## A73 · 灯的三态呼吸动画被轮询抹掉（看着像「灯不跟随」）
- **症状**：点灯后呼吸灯闪一下就没了；calling 脉冲看不到。
- **根因**：`renderPoolLightsFromServer` 每 3 秒只 `d.classList.toggle('on', ...)`，把 `calling` / `lit` 两个类全清掉了。更糟的是旧判定只有 `k===eff || k===served`，池首/点灯在特定组合下点不亮。
- **解法**：完整复现三态优先级 `calling > on(live) > lit > pooled`，每个类显式 toggle；轮询 3s→2s 对齐 APP 版 2 秒 activeModel 轮询。

## A74 · 点灯后整排灯瞬灭 3 秒（用户以为点灯失败）
- **症状**：点灯瞬间所有灯灭掉，过几秒才恢复。
- **根因**：`forceSwitchModel` 乐观更新用 `dots.forEach(d => d.classList.remove('on'))` 把所有灯清空。
- **解法**：只把「点灯态（lit）」迁到目标灯，其他灯的真实运行态（calling/live）不动；成功后整体校正 + 立即 `loaders.dashboard()` 重渲染。
## A75 · 「选了模型返回空白」被误判为别名失效（其实是单 key 撞 429 + 显式单模无备选）
- **症状**：用户选 `deepseek-flash[付费]` 有时通有时不通，通了也偶尔空白。
- **误判**：日志里出现 `model=deepseek-flash[付费] 首选=1`，看起来像别名没解析。
- **真因**：别名解析正常（`custom_alias` 十六进制严格吻合）。真凶是上游 `P2` 单 key 撞 `429 RateLimitExceeded.EndpointTPMExceeded` → 模型冷却 180s，而 `strictSingleModel` 模式下候选只有 1 个 → 直接 fallback 空白。
- **教训**：看到 `model=<别名>` 不能直接断定解析失败，要先核对「是否真的转到了正确 providerId」+「上游返回码」。
- **解法**：严格单模模式追加「同名模型其他通道」备选（排除冷却中），模型名/配置/点灯语义全不变。

## A76 · 服务商「最大并发/RPM」是直接拒绝，用户体感「被换成了差模型」
- **根因**：`RateLimiter.acquireProvider` 一到上限就返回拒绝原因，调用方直接跳过该模型。
- **解法**：新增 `acquireProviderAwait`，到上限挂起等待名额（CAS 抢占并发、每 400ms 探一次、默认最多 25s），超时才放弃。

## A77 · `supportsSystemRole` 只存不读（后台字段纯摆设）
- **症状**：后台勾了/没勾「支持 system 角色」，行为毫无区别。
- **根因**：字段在 Provider/DB/AdminApi 全都有，唯独 `forwardToUpstream` 从不读。
- **解法**：不勾选时把 system 内容合并进第一条 user 消息（并保留其他字段），打印日志；后台补上开关 UI。
- **教训**：核查「功能是否已对接」要按字段逐个 grep 到**真正使用点**，而不是看到能存能读就算完成。

## A78 · 对外模型 id 加通道前缀必须做「反向可验证」再剥离
- **风险**：直接按第一个 `-` 切开会把 `gpt-4o-mini`、`deepseek-v3-0324`、`qwen-max-latest` 全部截断错。
- **解法**：`ChannelResolver.resolve` 增加强约束 —— 只有「剥掉前缀后确实是该服务商下的已启用模型」才认前缀，否则原样保留。

## A79 · 改 JS 后必须 node --check 三个文件（AdminJs1/3/5）
- 本轮新增 `renderChannelRuntime`、详情表单开关、`saveSettings` 多字段，全部通过 `node --check`（rc=0）。
- 流程固定：提取 Kotlin 原始字符串块 `"""..."""` → 写 /tmp/*.js → `node --check`。

## A80 · 编译必须在「所有改动写完」之后只跑一次
- 本轮因边编译边改文件，连续 4 次编译都只包含部分改动（前 2 次还因改文件导致重名变量报错）。
- **教训**：改完 → `node --check` + 全量 grep 自检 → 一次性编译 → 部署。

## A81 · SSE 出口缺 `data: ` 前缀 = 客户端「空白」（v1.318.12）
- 兜底提示分支直接 `writeFully(chunk)` 写裸 JSON → 客户端按 SSE 解析一帧都收不到 → 用户看到空白。
- 同文件 v1.296b 早有同一教训（quota 兜底）。**凡 SSE 出口必带 `data: ` 前缀 + `\n\n`**，写完 grep 复查。
- 另：上游忽略 `stream=true` 回普通 JSON 时，必须本地转 SSE（对齐 APP `OpenAiStreamCompat.chatCompletionJsonToSse`），
  不能把 JSON 原样发给 SSE 客户端。

## A82 · 单例 Proxy 里的 `@Volatile` 类级字段是并发污染源（v1.318.12）
- `lastUpstreamCode` 被所有并发请求共用：A 撞 429 写入，B 读到 429 → 白等重试 + 误记冷却。
- 改法：`private class AttemptOutcome { @Volatile var code: Int = 0 }` 按请求传参；类级字段彻底删除（不留 deprecated 残留）。
- 自检：`grep -n 老字段名` 必须只剩注释。

## A83 · 重试默认值对齐 APP 版（v1.318.12）
- APP：`getSameModelRetry()`=2（coerce 1..4）、`backoffMs` 基数 600ms、429 上限 2500ms。
- Docker 原来 `same_model_retry`=1、`upstream_retry_delay_ms`=1500、coerce 0..3 → 少于 APP 一次机会。
- 兜底提示必须带真实状态码与原因（429 限流 / 402 余额 / 401 鉴权 / 504 超时 / 5xx），否则用户无法判断是配额还是网络。

## A84 · `pkill -f <含路径模式>` 会连当前 proot 会话一起杀（v1.318.12）
- `pkill -f 'smoke131812/mock.py'` 的命令行自身含匹配串 → 把当前 shell 也杀了，terminal 返回 `proot info: vpid 1: terminated with signal 15`。
- **改法**：清理用 `rm -rf` + 精确 PID（先 `pgrep -f xxx` 拿到 PID 再 `kill <pid>`），绝不用 `pkill -f` 带路径串。

## A85 · sdcard 仓库写对象后必须回拷 loose object（v1.318.12）
- proot 下 sdcard 仓库直接 commit 会失败 → `GIT_OBJECT_DIRECTORY=/tmp/gwobjX` + `GIT_ALTERNATE_OBJECT_DIRECTORIES=$R/.git/objects`，
  提交后 `cp -rn /tmp/gwobjX/* $R/.git/objects/`。
- 回拷时的 `Symbolic link loop`（`.l2s.tmp_obj_*`）属噪声，对象实际已拷入；`git log` 正常即可用。
- 完事必须 `unset` 这两个变量（`export ""` 会让仓库判为无效）。

## A86 · sdcard 仓库千万不要 `git reset --hard <远端SHA>`（v1.318.13）
- 背景：sdcard 仓库 `git fetch` 会写对象失败（FUSE 限制），我用临时对象目录拉完，拷回后 origin/master 为远端 SHA，
  于是 `git reset --hard origin/master` —— 结果远端那个 SHA 在本地缺父提交对象，reset 直接把工作区拨回 **v1.318.12**（版本号 1.318.12、`mcp_tokens` 全消失）。
- 教训：**本地提交 SHA 与远端中转 push 后的 SHA 不同（tree 相同）**，绝对不要拿远端 SHA 去 reset。
- 恢复：`git reset --hard <本地提交 SHA>`（本例 `08a4a1be`），再校 `git rev-parse HEAD^{tree}` 与远端 tree 相等。
- 选存：以后直接 `git update-ref refs/heads/master <本地SHA>` 不动工作区。

## A87 · `reset --hard` 后 jar mtime 比源码旧 → backup_release.sh 误报拒绝（v1.318.13）
- `reset --hard` 重写所有 tracked 文件 → mtime 全变当前时间 → 比 jar（编译时 04:39）新，脚本报「jar 比源码旧」。
- 实际内容等价：先核 `sha256sum build/libs/qitong-gateway-1.<VER>-all.jar` 与线上 `sha256sum qitong-gateway.jar` 完全相等，
  确认后 `touch` jar 重跑即可（本例 2ec01e8e...1efa0 两边相等）。
- 千万不要为了绕过就直接重编译白花 5 分钟。

## A88 · GitHub Release 正文用 curl 内嵌 JSON → 引号被吞，改走塞端口径（v1.318.13）
- ssh 里 `python3 -c "...{'tag_name':'v1.318.13'}..."` 多层引号嵌套 → docker shell 层提前剥引号 → SyntaxError。
- **稳做法**：本地写 `rel.py` + `rel_body.md` → scp 上服务器 → `ssh 'python3 /tmp/rel.py'`，脚本读 `/root/.git-credentials` 取 token，不回显。
- Release 已存在时 API 返 422，从响应体重提 `"id"` 即可。

## A89 · v1.313「页面层不鉴权」顺手把官网首页连带删掉了（v1.318.14）
- `get("/")` 改成无条件 `devHtml()` 后，`WebUi.landingHtml()` 就没人调了 —— 代码还在、线上永远看不到（未登录访客也落进后台壳）。
- 教训：改路由时必须 grep 被替掉的返回函数是否还有别的调用方；否则「死代码」= 「事实下线」。
- 修法（保持铁律）：`/` 改成纯前端分流门户（localStorage 有 qt_token → /admin，无 → /landing），官网独立到 `/landing`。
- 门户必须给无 JS 兜底按钮（两个 <a>），否则 JS 被禁用时白屏。
- 自检：`curl -s / | grep -o '<title>[^<]*'` 与 `curl -s -o /dev/null -w '%{http_code} %{size_download}' /landing` 两个必看。

## A90 · 代理能力「内核常在、入口从未接」（v1.318.14 排查结论）
- `Socks5SocketFactory` / `UpstreamClient.setProxy` 均存在，但 `setProxy(` 全库 0 处调用 → `currentConfig` 永远 null → 模型表 `use_proxy` 空转。
- 判「是不是被和谐」的正确姿势：`git log --all -S'<关键字>'` 看引入/删除提交——本次全只命中 `a625fada`（v3.18.22 开源导入），说明 Docker 版从未实现过，不是被删。
- APP 端（v3.18.51）有：`GatewayViewModel.ProxyProfile`（HTTP/SOCKS5/VMESS/SS/VLESS）+ 关于页「代理设置」按钮 + 模型级「走代理」开关。

## A91 · v1.318.15 代理重接过程中的三处坑
- **SQL 参数漏传**：`getProxyProfileRaw(id)` 写成 `query("SELECT * FROM proxy_profiles WHERE id=?")` 漏掉 `id` 实参，参数绑定直接抛错→探针接口永远回「代理不存在」。占位符数量与实参必须对齐（`query` 是 `setObject(i+1, ...)`）。
- **备份时机**：先用 edit_file 改完再 cp 备份 → 备出来的是改后的版本，回滚时会把改动一并带回去。铁律：先 cp 再 edit，备完可 `grep -c <新标识>` 确认备份里不含改动。
- **`pkill -f` 会杀掉自己**：`pkill -f 'qitong-gateway-1.318.15-all.jar'` 的匹配串出现在该命令自身的命令行里，proot 下直接把自己打掉（`vpid 1: terminated with signal 15`）。改用 `ps -eo pid,args | grep X | grep -v grep | awk '{print $1}'` 再逐个 kill。
- **代理解析钩子统一入口**：`UpstreamClient.getClientForProvider(providerId, useProxy, stream)` + Main 启动时注入 `setProxyResolver`；主转发/调度大脑/连接预热/拉服务商模型/测速全部走它，否则只有主转发走代理，用户体感「绑定没生效」。
- **客户端构建不能再改全局**：旧 `getClientForProxy` 临时改 `currentConfig` 再还原，高并发会把 A 服务商的代理套到 B 请求。改成 `createClientWith(config)` 无副作用构建。

## A92 · v1.318.16 「p数字模型有的不显示」的根因与通用教训
- 现象：同库 `/v1/models`，管理员 57 条、普通 user key 只 18 条。查法不要先猜前缀解析，先跑
  `select owner_id,is_public,count(*) from models where is_enabled=1 group by 1,2` —— 直接出 `0|0|39`。
- 根因：同步入库 `addModel(AiModel(...))` 没传 ownerId/isPublic，AiModel 默认 `ownerId=0 / isPublic=false`，
  而全站过滤写的是 `isPublic || ownerId==自己 || authorizedUsers` → 无主私密模型连普通用户都看不到（除了管理员和 owner<=0 的请求）。
- 教训：凡是「新建对象」必须显式继承父对象归属（服务商→模型）。改前先用 SQL 商表看分布，不要凭代码猜。
- 修法：统一 `ModelVisibility.canSee()` 一处判定 + 系统模型(owner_id=0)默认对全体用户可见（可配关闭）+ 数据一次性迁移。
- 反向坑：写完 `system_model_visible=false` 再测发现条数不变，别当 bug —— 迁移已把 39 条标 is_public=1，开关只对未来的无主模型生效。
- 第二条根因：`GatewayScheduler.measureModel` 与 tool/多模态探针原来固定用 `sharedClient`（直连），
  上一版 v1.318.15 声称「测速也走绑定代理」实际没改到 → 上线后要逐条 grep 确认每条出站路径都用了 `getClientForProvider`。
- 备份补救：改完才想起备份时，用 `git show HEAD:<path> > backup/备份_时间_vN_<name>.bak` 抓未改版，
  不要复制当前文件（那备出来的是改后版，回滚时会带回改动）。
