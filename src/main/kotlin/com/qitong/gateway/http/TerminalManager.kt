package com.qitong.gateway.http

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 沙盒 Linux 终端管理器（全部临时会话，进程用完即焚，不做长期保留）
 *  - 会话仅是内存容器：每次 exec 独立 /bin/sh -c 执行（无持久 shell，安全）
 *  - 支持危险命令黑名单 + 10 秒超时 + 输出截断
 *  - 自动清理 30 分钟未活动的会话
 */
object TerminalManager {

    data class TermSession(
        val id: String,
        val label: String,
        val createdAt: Long,
        var lastActiveAt: Long = System.currentTimeMillis(),
        var commands: Int = 0,
        var output: StringBuilder = StringBuilder(),
        var ttlMinutes: Int = 30, // 0 = 永久；>0 = 该时长（分钟）无操作自动清理
        var ownerUserId: Long = 0 // ★ v79 沙盒按用户隔离：0=全局/管理员；>0=该用户私有
    )

    private val sessions = ConcurrentHashMap<String, TermSession>()
    private val idSeq = AtomicLong(1000)

    private val dangerous = listOf(
        "rm -rf /", "rm -rf /*", "rm -fr /", "mkfs", "dd if=", "shutdown", "reboot", ":(){",
        "format", "fdisk", "chmod 777 /", "chown -R", "> /dev/sda", "curl.*|.*sh",
        // ★ v68 加固：docker 全家桶（删容器/镜像/卷/网络/服务） + 高危系统操作
        "docker rm", "docker rmi", "docker volume", "docker network", "docker compose down", "docker-compose down",
        "docker stop", "docker kill", "docker system prune", "docker builder prune", "docker image prune",
        "docker container prune", "docker restart", "docker update --restart=no",
        "systemctl stop", "systemctl disable", "service docker stop", "kill -9 1",
        "umount", "mount -o", "mv /", "cp -r / /", "tar -czf /", "tar czf /", "wget.*|.*sh",
        "echo.*> /etc", "crontab -r", "userdel", "groupdel", "passwd -d", "visudo",
        "find / -delete", "find / -exec rm", "dd if=/dev/zero", "mkfs.ext", "mkfs.xfs",
        ":(){ :|:& };:"
    )

    /** 创建临时终端会话（ttlMinutes: 0=永久；默认30分钟无操作清理；ownerUserId: 沙盒用户隔离） */
    fun create(label: String = "", ttlMinutes: Int = 30, ownerUserId: Long = 0): TermSession {
        cleanup()
        val id = "term-" + idSeq.incrementAndGet()
        val s = TermSession(
            id = id,
            label = label.ifBlank { "终端会话 " + id + "-" + (sessions.size + 1) },
            createdAt = System.currentTimeMillis(),
            ttlMinutes = ttlMinutes.coerceIn(0, 24 * 60 * 365), // 0..永久，上限1年
            ownerUserId = ownerUserId
        )
        sessions[id] = s
        return s
    }

    /** ★ v79 按用户列出会话（管理员看全部；普通用户只看自己的） */
    fun list(userId: Long = 0): List<TermSession> {
        cleanup()
        val all = sessions.values.sortedByDescending { it.lastActiveAt }
        return if (userId == 0L) all else all.filter { it.ownerUserId == 0L || it.ownerUserId == userId }
    }

    /** ★ v79 校验会话归属：管理员可操作全部，普通用户只能操作自己的（owner=0 的全局会话普通用户也可用） */
    fun canAccess(id: String, userId: Long): Boolean {
        if (userId == 0L) return true  // 管理员/系统
        val s = sessions[id] ?: return false
        return s.ownerUserId == 0L || s.ownerUserId == userId
    }

    /** 调整会话时长（0=永久；>0=分钟）；返回调整后是否成功 */
    fun setTtl(id: String, ttlMinutes: Int): Boolean {
        val s = sessions[id] ?: return false
        s.ttlMinutes = ttlMinutes.coerceIn(0, 24 * 60 * 365)
        s.lastActiveAt = System.currentTimeMillis()
        return true
    }

    /** 关闭临时会话（删除内存记录） */
    fun close(id: String): Boolean = sessions.remove(id) != null
    fun closeAll() { sessions.clear() }
    fun get(id: String): TermSession? = sessions[id]

    // ★ v65 异步任务：长命令后台跑，大模型可轮询 terminal_status 拿结果（自主 Agent 式等待）
    // ★ v1.290 实时化改造：原实现只在 finally 一次性赋值 t.output，
    //   用户/前端在任务跑的过程中完全看不到输出，只能干等 → 体验像"卡死"。
    //   现改为「增量缓冲」：读线程每读到一块就 append 到同一个线程安全缓冲区，
    //   asyncStatus / SSE 端点随时可取当前快照，前端就能看到滚动输出（真实时终端）。
    data class AsyncTask(
        val id: String,
        val cmd: String,
        val startedAt: Long,
        @Volatile var done: Boolean = false,
        @Volatile var ok: Boolean = true,
        @Volatile var exitCode: Int = -1,
        /** 已读到的字节总数（用于前端判断是否有新输出） */
        @Volatile var totalBytes: Long = 0L,
        /** 最后一次输出时间（用于前端显示"仍在输出"还是"静默中"） */
        @Volatile var lastOutputAt: Long = 0L,
        /** 是否因超时/超限被强制终止（前端显示不同提示） */
        @Volatile var terminated: Boolean = false,
        /** ★ v1.290 进程句柄：支持前端/管理员主动中止长命令（原来只能干等 5 分钟超时） */
        @Volatile var proc: Process? = null
    ) {
        /** 增量缓冲（线程安全，读线程写、请求线程读） */
        private val buf = StringBuilder()
        /** 输出字节上限（超出截断，防内存爆） */
        private val hardLimit = 512 * 1024

        /** 追加一块输出（读线程调用） */
        fun append(chunk: String) {
            if (chunk.isEmpty()) return
            synchronized(buf) {
                if (buf.length >= hardLimit) return
                val room = hardLimit - buf.length
                buf.append(if (chunk.length <= room) chunk else chunk.substring(0, room))
            }
            totalBytes += chunk.length.toLong()
            lastOutputAt = System.currentTimeMillis()
        }

        /** 追加收尾提示（超时/截断等，不占用正常输出区） */
        fun appendTail(note: String) {
            synchronized(buf) { if (buf.length < hardLimit) buf.append(note) }
            lastOutputAt = System.currentTimeMillis()
        }

        /** 取当前已产生的全部输出（快照，随时可调用，任务未结束也能取到部分输出） */
        fun snapshot(): String = synchronized(buf) { buf.toString() }

        /** 取自 fromOffset 之后的新增输出，返回 (增量文本, 新offset) —— SSE 增量推送用 */
        fun deltaFrom(fromOffset: Int): Pair<String, Int> = synchronized(buf) {
            if (fromOffset >= buf.length) "" to buf.length
            else {
                val start = fromOffset.coerceAtLeast(0)
                buf.substring(start) to buf.length
            }
        }
    }
    private val asyncTasks = ConcurrentHashMap<String, AsyncTask>()
    private val asyncSeq = AtomicLong(2000)

    /** 启动异步任务（后台线程跑，不阻塞；适合长命令/大输出）。输出实时可查，不必等结束。 */
    fun startAsync(cmd: String): String {
        if (cmd.isBlank()) return "任务命令为空"
        if (cmd.length > 1000) return "⚠️ 命令太长（限1000字符）"
        if (dangerous.any { cmd.contains(it) }) return "⛔ 危险命令已拦截"
        // ★ v1.290 防止任务表无限膨胀（原来只靠 cleanupAsync 手动调用，前端从没调 → 长跑必爆内存）
        if (asyncTasks.size > 60) cleanupAsync()
        if (asyncTasks.size > 200) return "⛔ 并发异步任务过多（>200），请先等待或清理旧任务"
        val id = "task-" + asyncSeq.incrementAndGet()
        val t = AsyncTask(id, cmd, System.currentTimeMillis())
        asyncTasks[id] = t
        // ★ 守护线程：不阻止 JVM 退出；命名便于 jstack 排查
        val th = Thread({
            try {
                val proc = ProcessBuilder("/bin/sh", "-c", cmd).redirectErrorStream(true).start()
                t.proc = proc
                t.lastOutputAt = System.currentTimeMillis()
                val reader = proc.inputStream.bufferedReader()
                val buf = CharArray(4096)
                var total = 0L
                while (true) {
                    val n = reader.read(buf)
                    if (n <= 0) break
                    total += n
                    // ★ 实时：每读到一块立即进缓冲，外部立刻可见（这就是"真实时"的关键）
                    t.append(String(buf, 0, n))
                    if (total > 512_000L) {
                        proc.destroyForcibly()
                        t.terminated = true
                        t.appendTail("\n…输出超 512KB 已截断并终止进程…")
                        break
                    }
                }
                val waitOk = proc.waitFor(5, TimeUnit.MINUTES)
                if (!waitOk) {
                    proc.destroyForcibly()
                    t.terminated = true
                    t.appendTail("\n⚠️ 任务超时（5分钟）已终止")
                    t.ok = false
                } else {
                    t.exitCode = runCatching { proc.exitValue() }.getOrDefault(-1)
                    t.ok = t.exitCode == 0
                    if (t.snapshot().isBlank()) t.appendTail("(无输出)")
                }
            } catch (e: Exception) {
                // ★ v1.290 若已主动中止/已判定失败，别再补一条"Bad file descriptor"之类的噪音错误
                if (!t.terminated) {
                    t.appendTail("❌ 执行失败：${e.message}")
                    t.ok = false
                }
            } finally {
                t.done = true
                t.proc = null   // ★ 及时释放句柄，避免长期持有已结束进程
            }
        }, "qt-term-$id")
        th.isDaemon = true
        th.start()
        return "✅ 异步任务已启动（输出实时可查）\n🆔 ID: $id\n📋 命令: $cmd\n\n" +
            "· 模型侧：terminal_status(id=$id) 随时查当前进度\n" +
            "· 前端侧：/api/terminal/stream?id=$id 可实时滚动看日志"
    }

    /** 查询异步任务状态（★ v1.290：运行中也返回已产生的部分输出，不再是"请等待"空话） */
    fun asyncStatus(id: String): String {
        val t = asyncTasks[id] ?: return "❌ 任务不存在或已过期（task-xxx）"
        val secs = (System.currentTimeMillis() - t.startedAt) / 1000
        val snap = t.snapshot()
        return if (!t.done) {
            val idle = (System.currentTimeMillis() - t.lastOutputAt) / 1000
            buildString {
                append("⏳ 任务运行中…（已执行 ${secs} 秒")
                if (idle >= 3) append("，已 ${idle} 秒无新输出")
                append("）\n📋 命令: ${t.cmd}\n")
                if (snap.isNotBlank()) {
                    append("📤 当前输出（实时，共 ${t.totalBytes} 字节）：\n")
                    append(snap.takeLast(4000))
                    append("\n\n…仍在运行，稍后再查可看到更多")
                } else {
                    append("📤 暂无输出（进程可能还在启动或静默执行中）")
                }
            }
        } else {
            buildString {
                append(if (t.ok) "✅ 任务完成" else "❌ 任务结束（退出码 ${t.exitCode}）")
                append("\n📋 命令: ${t.cmd}\n⏱ 耗时: ${secs} 秒\n📤 输出:\n")
                append(snap.take(100_000).ifBlank { "(无输出)" })
            }
        }
    }

    /** ★ v1.290 供前端轮询/SSE 用的结构化状态 */
    fun asyncStatusData(id: String): Map<String, Any?>? {
        val t = asyncTasks[id] ?: return null
        return mapOf(
            "id" to t.id,
            "cmd" to t.cmd,
            "done" to t.done,
            "ok" to t.ok,
            "exitCode" to t.exitCode,
            "running" to !t.done,
            "elapsedSec" to (System.currentTimeMillis() - t.startedAt) / 1000,
            "idleSec" to (System.currentTimeMillis() - t.lastOutputAt) / 1000,
            "bytes" to t.totalBytes,
            "output" to t.snapshot()
        )
    }

    /** ★ v1.290 SSE 增量：取 id 任务自 offset 之后的新输出 */
    fun asyncDelta(id: String, offset: Int): Triple<Boolean, String, Int>? {
        val t = asyncTasks[id] ?: return null
        val (delta, next) = t.deltaFrom(offset)
        return Triple(t.done, delta, next)
    }

    /** ★ v1.290 供前端/Agent 直接启动任务（返回 AsyncTask 供 SSE 使用） */
    fun startAsyncTask(cmd: String): AsyncTask? {
        val msg = startAsync(cmd)
        if (!msg.startsWith("✅")) return null
        return asyncTasks.values.lastOrNull { it.cmd == cmd }
    }

    /** 列出所有异步任务（管理员排查用，只给摘要不给全量输出） */
    fun listAsync(): List<Map<String, Any?>> = asyncTasks.values.sortedByDescending { it.startedAt }.map {
        mapOf(
            "id" to it.id, "cmd" to it.cmd.take(200), "done" to it.done, "ok" to it.ok,
            "exitCode" to it.exitCode, "bytes" to it.totalBytes,
            "elapsedSec" to (System.currentTimeMillis() - it.startedAt) / 1000
        )
    }

    /** 清理过期异步任务（完成超过10分钟移除） */
    fun cleanupAsync() {
        val now = System.currentTimeMillis()
        // ★ v1.290 修正口径：原来用 startedAt 判断，"跑了 11 分钟才结束"的任务会被立刻清掉，
        //   导致前端刚拿到结束状态再查就 404。改用 lastOutputAt（无输出则用 startedAt）计时。
        asyncTasks.entries.removeIf { (_, t) ->
            t.done && now - (if (t.lastOutputAt > 0) t.lastOutputAt else t.startedAt) > 10 * 60 * 1000L
        }
    }

    /**
     * ★ v1.290 主动中止异步任务（原来只能等 5 分钟超时，长命令如 docker pull 完全无法打断）
     * 返回 (是否找到任务, 提示语)
     */
    fun stopAsync(id: String): Pair<Boolean, String> {
        val t = asyncTasks[id] ?: return false to "任务不存在或已过期"
        if (t.done) return true to "任务已结束，无需中止"
        val p = t.proc
        if (p == null) return true to "任务正在启动中，请稍后再试"
        return try {
            p.destroy()                                  // SIGTERM，先礼
            if (!p.waitFor(1500, TimeUnit.MILLISECONDS)) p.destroyForcibly()  // 再兵
            t.terminated = true
            t.ok = false
            t.appendTail("\n⛔ 已被手动中止")
            true to "已中止任务 $id"
        } catch (e: Exception) {
            false to "中止失败：${e.message}"
        }
    }

    /** 一次性执行命令（不建会话，用于工作流/技能；危险拦截+超时） */
    fun runOnce(cmd: String): String {
        if (cmd.isBlank()) return "(无输出)"
        if (cmd.length > 500) return "⚠️ 命令太长"
        if (dangerous.any { cmd.contains(it) }) return "⛔ 危险命令已拦截"
        return try {
            val proc = ProcessBuilder("/bin/sh", "-c", cmd).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText()
            if (!proc.waitFor(10, TimeUnit.SECONDS)) { proc.destroyForcibly(); "⚠️ 命令超时（10秒）已终止\n$out" }
            else out.ifBlank { "(无输出)" }.take(2000)
        } catch (e: Exception) { "❌ 执行失败：${e.message}" }
    }

    /** 在临时会话中执行命令 */
    fun exec(id: String, cmd: String): Pair<Boolean, String> {
        cleanup()
        val s = sessions[id] ?: return false to "会话不存在或已关闭，请重新创建终端"
        if (cmd.isBlank()) return true to "(无输出)"
        if (cmd.length > 500) return true to "⚠️ 命令太长（限500字符）"
        if (dangerous.any { cmd.contains(it) }) return true to "⛔ 危险命令已拦截"
        s.lastActiveAt = System.currentTimeMillis()
        s.commands++
        val out = try {
            val proc = ProcessBuilder("/bin/sh", "-c", cmd)
                .redirectErrorStream(true)
                .start()
            val text = proc.inputStream.bufferedReader().readText()
            if (!proc.waitFor(10, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                "⚠️ 命令超时（10秒）已终止\n$text"
            } else text.ifBlank { "(无输出)" }
        } catch (e: Exception) {
            "❌ 执行失败：${e.message}"
        }
        val shown = out.take(2000)
        s.output.append("$ ").append(cmd).append("\n").append(shown).append("\n\n")
        // 输出日志只保留最近 10 条
        val keep = s.output.toString().lines().takeLast(300).joinToString("\n")
        s.output = StringBuilder(keep)
        return true to shown
    }

    /** 清理过期会话：ttlMinutes>0 且超时未活动的清理；ttl=0（永久）不清理 */
    private fun cleanup() {
        val now = System.currentTimeMillis()
        sessions.entries.removeIf { (_, s) ->
            s.ttlMinutes > 0 && now - s.lastActiveAt > s.ttlMinutes.toLong() * 60 * 1000L
        }
    }

    // ============ ★ v1.104 文件管理（读/写/列目录/搜索） ============

    /** 列出目录内容（真实服务器目录，即容器挂载卷），返回 名称/类型/大小/修改时间 */
    fun listDir(path: String): Pair<Boolean, String> {
        return try {
            val base = java.io.File(path)
            if (!base.exists()) return false to "目录不存在：$path"
            if (!base.isDirectory) return false to "不是目录：$path"
            // ★ v1.230 修复假空：listFiles() 在无权限目录会返回 null，不能再当空目录
            val files = base.listFiles()
            if (files == null) return false to "无权限读取该目录（容器内无访问权限）：$path"
            val items = files.sortedWith(compareBy({ it.isFile }, { it.name.lowercase() }))
            if (items.isEmpty()) return true to "（空目录）$path"
            val sb = StringBuilder()
            items.forEach { f ->
                val name = f.name
                val type = if (f.isDirectory) "📁" else "📄"
                val size = if (f.isFile) {
                    when {
                        f.length() >= 1024 * 1024 * 1024L -> "%.1fG".format(f.length() / 1024.0 / 1024 / 1024)
                        f.length() >= 1024 * 1024L -> "%.1fM".format(f.length() / 1024.0 / 1024)
                        f.length() >= 1024 -> "%.1fK".format(f.length() / 1024.0)
                        else -> "${f.length()}B"
                    }
                } else "-"
                val mod = java.text.SimpleDateFormat("MM-dd HH:mm").format(java.util.Date(f.lastModified()))
                sb.append("$type $name\t$size\t$mod\n")
            }
            true to sb.toString().ifBlank { "（空目录）$path" }
        } catch (e: Exception) {
            false to "列出目录失败：${e.message}"
        }
    }

    /** 读取文件内容（限 200KB 防内存爆） */
    fun readFile(path: String): Pair<Boolean, String> {
        return try {
            val f = java.io.File(path)
            if (!f.exists()) return false to "文件不存在：$path"
            if (f.isDirectory) return false to "这是目录，用文件管理器浏览：$path"
            if (f.length() > 200 * 1024) return false to "文件过大（${f.length() / 1024}KB），仅支持预览 200KB 以内文本"
            val text = f.readText(Charsets.UTF_8).take(100_000)
            true to text.ifBlank { "（空文件）" }
        } catch (e: Exception) {
            false to "读取失败：${e.message}"
        }
    }

    /** 写文件（自动创建父目录） */
    fun writeFile(path: String, content: String): Pair<Boolean, String> {
        return try {
            val f = java.io.File(path)
            f.parentFile?.mkdirs()
            f.writeText(content, Charsets.UTF_8)
            true to "✅ 已写入 ${f.absolutePath}（${content.length} 字符）"
        } catch (e: Exception) {
            false to "写入失败：${e.message}"
        }
    }

    /** ★ v1.104 重命名文件/目录 */
    fun renameFile(path: String, newName: String): Pair<Boolean, String> {
        return try {
            val f = java.io.File(path)
            if (!f.exists()) return false to "路径不存在：$path"
            if (newName.isBlank()) return false to "新名称不能为空"
            val parent = f.parentFile ?: return false to "无法定位父目录"
            val dest = java.io.File(parent, newName)
            if (dest.exists()) return false to "目标已存在：$newName"
            if (f.renameTo(dest)) true to "✅ 已重命名：${f.name} → $newName"
            else false to "重命名失败（可能是权限或跨设备）"
        } catch (e: Exception) {
            false to "重命名失败：${e.message}"
        }
    }

    /** ★ v1.104 删除文件/空目录（危险拦截：禁止删 / 根、/data 根、工作区根） */
    fun deleteFile(path: String): Pair<Boolean, String> {
        return try {
            val f = java.io.File(path)
            if (!f.exists()) return false to "路径不存在：$path"
            // 安全护栏：禁止删除关键根目录
            val abs = f.absolutePath
            if (abs == "/" || abs == "/data" || abs == "/opt" || abs.startsWith("/data/qitong")) {
                return false to "⛔ 出于安全考虑，禁止删除该路径：$abs"
            }
            if (f.isDirectory) {
                val children = f.listFiles()?.size ?: 0
                if (children > 0) return false to "目录非空（${children}项），请先清空或用终端 rm"
            }
            if (f.delete()) true to "🗑 已删除：${f.name}"
            else false to "删除失败（权限不足或文件占用）"
        } catch (e: Exception) {
            false to "删除失败：${e.message}"
        }
    }

    /** 搜索文件名（fileGlob 风格） */
    fun globFiles(basePath: String, pattern: String, depth: Int = 3): Pair<Boolean, String> {
        return try {
            val base = java.io.File(basePath)
            if (!base.exists() || !base.isDirectory) return false to "目录不存在：$basePath"
            val kw = pattern.trim().lowercase()
            val results = mutableListOf<String>()
            fun walk(dir: java.io.File, d: Int) {
                if (d > depth || results.size >= 100) return
                dir.listFiles()?.forEach { f ->
                    if (f.name.lowercase().contains(kw)) results.add(f.absolutePath)
                    if (f.isDirectory) walk(f, d + 1)
                }
            }
            walk(base, 0)
            if (results.isEmpty()) true to "未找到含「$pattern」的文件（深度${depth}）"
            else true to "🔍 找到 ${results.size} 个（深度${depth}）：\n" + results.joinToString("\n")
        } catch (e: Exception) {
            false to "搜索失败：${e.message}"
        }
    }

    // ============ ★ v1.104 SSH 远程连接（本地沙盒 + 远程SSH） ============
    // ★ v1.104 配置持久化到数据库（重启不丢）：内存作读缓存，读写都走 DB

    data class SshConfig(
        val name: String,
        val host: String,
        val port: Int = 22,
        val username: String,
        val password: String = "",
        val privateKey: String = ""
    )

    @Volatile
    private var sshDb: com.qitong.gateway.db.Database? = null
    private val sshConfigs = ConcurrentHashMap<String, SshConfig>()

    /** 绑定数据库（Main 启动时调用，用于持久化 SSH 配置） */
    fun bindSshDb(db: com.qitong.gateway.db.Database) {
        sshDb = db
        // 启动时从 DB 加载已保存的 SSH 配置到内存缓存
        runCatching {
            db.listSshConfigs().forEach { m ->
                val name = (m["name"] as? String) ?: return@forEach
                sshConfigs[name] = SshConfig(
                    name = name,
                    host = (m["host"] as? String) ?: "",
                    port = (m["port"] as? Number)?.toInt() ?: 22,
                    username = (m["username"] as? String) ?: "",
                    password = if ((m["hasPassword"] as? Boolean) == true) (db.getSshConfig(name)?.get("password") as? String ?: "") else ""
                )
            }
            println("[Terminal] SSH 配置已从数据库加载 ${sshConfigs.size} 条")
        }.onFailure { e -> System.err.println("[Terminal] SSH 配置加载失败: ${e.message}") }
    }

    /** 保存 SSH 配置（name 唯一，重复覆盖；写内存 + 写 DB 持久化） */
    fun saveSshConfig(cfg: SshConfig): Boolean {
        if (cfg.name.isBlank() || cfg.host.isBlank() || cfg.username.isBlank()) return false
        sshConfigs[cfg.name] = cfg
        // 持久化到 DB（重启不丢）
        runCatching { sshDb?.saveSshConfig(cfg.name, cfg.host, cfg.port, cfg.username, cfg.password, cfg.privateKey) }
        return true
    }

    fun listSshConfigs(): List<Map<String, Any?>> = sshConfigs.values.map {
        mapOf("name" to it.name, "host" to it.host, "port" to it.port, "username" to it.username, "hasPassword" to it.password.isNotBlank())
    }

    /** 删除 SSH 配置（内存 + DB） */
    fun deleteSshConfig(name: String): Boolean {
        sshConfigs.remove(name)
        runCatching { sshDb?.deleteSshConfig(name) }
        return true
    }

    /** 获取完整配置（含密码，供执行用） */
    private fun getSshConfig(name: String): SshConfig? = sshConfigs[name]

    /** 通过 SSH 执行远程命令（复用 sshpass；工作目录可指定，0=默认家目录） */
    fun sshExec(cfgName: String, cmd: String, workdir: String = ""): Pair<Boolean, String> {
        val cfg = sshConfigs[cfgName] ?: return false to "SSH 配置不存在：$cfgName"
        if (cmd.isBlank()) return true to "(无输出)"
        if (dangerous.any { cmd.contains(it) }) return true to "⛔ 危险命令已拦截"
        return try {
            val fullCmd = if (workdir.isNotBlank()) "cd $workdir && $cmd" else cmd
            val pb = ProcessBuilder(
                "sshpass", "-p", cfg.password,
                "ssh", "-o", "StrictHostKeyChecking=no", "-o", "ConnectTimeout=10",
                "-p", cfg.port.toString(),
                "${cfg.username}@${cfg.host}", fullCmd
            ).redirectErrorStream(true)
            val proc = pb.start()
            val out = proc.inputStream.bufferedReader().readText()
            if (!proc.waitFor(15, TimeUnit.SECONDS)) { proc.destroyForcibly(); false to "⚠️ SSH 命令超时（15秒）已终止\n$out" }
            else true to out.ifBlank { "(无输出)" }.take(3000)
        } catch (e: Exception) {
            false to "SSH 执行失败：${e.message}"
        }
    }

    /** SSH 测连接 */
    fun sshTest(cfgName: String): Pair<Boolean, String> {
        val cfg = sshConfigs[cfgName] ?: return false to "SSH 配置不存在：$cfgName"
        return try {
            val proc = ProcessBuilder(
                "sshpass", "-p", cfg.password,
                "ssh", "-o", "StrictHostKeyChecking=no", "-o", "ConnectTimeout=8",
                "-p", cfg.port.toString(),
                "${cfg.username}@${cfg.host}", "echo __SSH_OK__ && pwd && whoami"
            ).redirectErrorStream(true).start()
            val out: String = proc.inputStream.bufferedReader().readText()
            val waitedOk: Boolean = proc.waitFor(15, TimeUnit.SECONDS)
            val okFlag: Boolean = waitedOk && out.contains("__SSH_OK__")
            if (proc.isAlive) proc.destroyForcibly()
            if (okFlag) true to "✅ SSH 连接成功（${cfg.host}:${cfg.port}）\n$out"
            else false to "❌ SSH 连接失败：$out"
        } catch (e: Exception) {
            false to "SSH 连接异常：${e.message}"
        }
    }
}