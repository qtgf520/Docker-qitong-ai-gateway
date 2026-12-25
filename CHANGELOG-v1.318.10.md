# v1.318.10 发布存档（2026-12-25）

## 版本事实
- 版本：1.318.10（父版本 1.318.9 / GitHub 3dfc642）
- commit：740315e（线性接续 3dfc642，无分叉）
- tag：v1.318.10
- Release ID：497039259
- jar：build/libs/qitong-gateway-1.318.10-all.jar  40,572,624 B
- sha256：5fa51ba6f3e8dbe11b613adfd70200de3541c50e682288fc2caaf26ca3584417
- 改动规模：8 文件，+135 / -49
- 工作区与 origin/master 均为 740315e，工作区干净（status 0）

## 本轮修复的 3 类真缺陷

### 1. 功能级：弹窗键盘避让彻底失效
`WebUi.kt` 文件末尾 `.modal-box{max-height:88dvh}` 位于 `@media(max-width:640px)` 块之后，
与块内 `.modal-box{max-height:min(92dvh,var(--vvh,92dvh))}` 特异性相同，直接覆盖成死代码。
手机软键盘弹出时弹窗输入框/保存按钮被挡住。已删该冗余兜底（基础声明本就有 88vh/88dvh）。

**新铁律**：CSS 兜底规则若在媒体查询之后且特异性不高于功能规则，会静默废掉功能规则。
兜底一律并入基础声明，或写在媒体查询内且置于功能规则之前。

### 2. 性能级：首页轮询风暴
`AdminJs1.kt` 2s 轮询内 renderPoolLightsFromServer / renderLiveModel / renderChannelRuntime
各发一次 `/api/gateway/forced-pool/status`（3 次/2s），首屏初始化再重复 2 次。
抽出 `applyPoolStatus(d)` 统一消费一次响应并分发 `drawLiveModel(d)` / `drawChannelRuntime(d)`；
两个 draw 降为纯渲染不再取数。轮询体与首屏均收敛为 1 次。
实测 6 秒内 3 次（修复前 9 次）。

**新铁律**：同一份数据只许一个函数持有取数职责，其余只接数据渲染（`drawXxx(d)` 命名）。

### 3. 视觉级：字号低于产品红线
`.pool-move` 9px；`.side-brand-sub` / `.sort-ind` / `.msg-time` / `.sg-caret` /
`.chat-conv-ops .btn-ghost` 10px → 全部 ≥11.5px；`th` / `.badge` / 移动端模型选择器 → 12px。

### 附带
- 补 `.live-dot.pooled` / `.live-dot.idle`（JS 在用但 CSS 从未定义，空闲通道圆点退化灰底）
- `--orange` 项目不存在 → `--amber`
- `.topbar` / `.content` / `.sidebar` 加 `env(safe-area-inset-top)` 刘海屏避让

## 验证证据
- `node --check` 10 个 AdminJs 文件 + 合并体全部 exit=0（508,461 字符）
- 本地实例 18091：34 个 view 全部 active，`window.__errs` 与控制台零报错
- forced-pool/status 实测 6s 内 3 次（期望 3）
- CSS 层叠核验：注释外已无独立 `88dvh` 规则，`--vvh` 规则位于末位

## ⚠️ 未完成：线上部署（被凭据丢失阻塞）
- 线上仍为 1.318.9（`http://103.23.149.120:18080/api/status` uptime 255882）
- SSH 22 端口开放，但 `/root/.ssh/` 仅剩 known_hosts，`hk_server_key` / `id_ed25519` /
  `qitong_app1_deploy` 全部丢失，且全盘（含备份、workspace、sdcard）无任何副本
- 密码登录、其他端口（2222）、Docker API（2375/2376）均不可用
- 需用户提供以下任一：SSH 私钥 / 服务器密码 / 服务器端可执行部署的通道

## 环境迁移踩坑（重要）
- 工作区：`/storage/emulated/0/Operit2工作区/identities/identity-1797355260342-1606b276/docker-qitong-111`
  （旧 `/data/user/0/com.ai.assistance.operit/files/workspace/...` 已不存在）
- Gradle：`/root/gradle-9.1.0/bin/gradle`（旧的 `/root/gradle/gradle-9.1.0/bin/` 不存在），JDK 21.0.13
- 编译**不能带 `--offline`**：迁移后缓存丢失，kotlin jvm 2.3.10 的 plugin marker 只有 2.2.20。
  走阿里云/华为镜像，首次联网编译约 7 分钟
- 编译必须分离：`setsid nohup ... > /tmp/gbN.log 2>&1 &` + 轮询 `grep EXIT=`
- **sdcard 上的 `.git` 无法写对象**（`unable to write .git/objects/xx/...` / pack rename 失败），
  但 `touch` 测试显示目录可写 → proot link2symlink 层与 sdcard 的兼容问题。
  解法：`GIT_OBJECT_DIRECTORY=/tmp/xxx` + `GIT_ALTERNATE_OBJECT_DIRECTORIES=<sdcard>/.git/objects`
  完成 add/commit/fetch，再把 `/tmp/xxx` 内容 `tar` 合并回 `.git/objects`
- `pkill -f 'gw.jar'` 会匹配到自身 shell 导致自杀，须用 `ps -eo pid,args | grep | awk | kill` 或正则转义
- proot 下 `cmd &` 常被吞，后台常驻任务须写成独立 `.sh` 再 `setsid nohup /path/x.sh < /dev/null &`
- `write_file` / `edit_file` 传 `/storage/emulated/0/...` 绝对路径会映射到插件隔离目录；
  用相对路径才落到真实工作区

## Git 仓库修复过程
1. 原 `.git` 损坏：refs/heads/master = 3dfc642 对象丢失，origin/master 560fb6b 也丢失
2. 用 `.git.bak_20261207_131539_ff`（186MB，HEAD=b69567e v1.313.11，fsck 仅 dangling）做骨干
3. 但 sdcard 写对象失败 → 先用 `/tmp/objs3` + alternates 提交出 `165e077`
4. 后发现 GitHub 可达，`/tmp/work` 浅克隆拿到正确的 3dfc642（v1.318.9）
5. rsync 工作区 → `/tmp/work`，提交得 740315e（仅 8 文件 diff，范围精确）
6. push `3dfc642..740315e` 成功；对象 tar 合并回 sdcard，`update-ref` 重置 master
