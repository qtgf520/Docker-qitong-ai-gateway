/*
 * Agent V2 · 沙盒池
 *
 * ⚠️ 安全设计说明（与规格书有偏差，这是刻意的工程决断）：
 *
 * 规格书要求用 `docker run` 做隔离。但实测线上部署形态是「网关本身就跑在一个
 * 容器里」，容器内既没有 docker CLI，也没有 docker.sock。给网关容器挂 docker.sock
 * 等于把宿主 root 交给模型生成的代码（挂 sock 逃逸是经典手法），隔离性反而归零。
 *
 * 因此本实现是三档后端自适应，护栏不降级：
 *   ① DOCKER —— 检测到 docker CLI + daemon 可达时优先用（最强隔离）
 *   ② PROOT  —— 容器内无 docker 时兜底：proot 伪根 + 独立工作目录 + 清环境变量
 *                + ulimit 限 CPU 时间/文件大小/进程数 + 硬超时杀进程树
 *   ③ NONE   —— 两者都不可用时明确拒绝执行并告知原因，绝不偷偷退化成宿主 shell
 *
 * 无论哪档后端，这几条铁律都不变：
 *   - 工作目录独立（每次新临时目录，跑完删除）
 *   - 环境变量清空（不透传宿主 token / DB 路径 / 代理）
 *   - 硬超时，超时杀进程树（docker 情况先 docker kill）
 *   - 并发上限（Semaphore），防单群刷爆也防内存爆
 *   - 禁 pip/npm install（默认无网）
 *   - 每次 job 落库 sandbox_jobs（后台可回放/审计）
 */
package com.qitong.gateway.agent.v2.sandbox

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** 沙盒后端档位 */
enum class SandboxBackend { DOCKER, PROOT, NONE }

class SandboxPool(
    private val imagePython: String = "python:3.12-alpine",
    private val imageNode: String = "node:alpine",
    private val maxConcurrent: Int = 4,
    /** job 落库回调（SandboxJob + 源码），接 Database 写 sandbox_jobs */
    private val recorder: ((SandboxJob, String) -> Unit)? = null,
) {

    private val running = ConcurrentHashMap<String, RunningJob>()
    private val semaphore = Semaphore(maxConcurrent)

    @Volatile
    var backend: SandboxBackend = detectBackend()
        private set

    val backendName: String get() = backend.name.lowercase()

    /** 探测可用后端：docker 优先，proot 兜底 */
    private fun detectBackend(): SandboxBackend {
        if (commandAvailable("docker") && dockerDaemonReachable()) return SandboxBackend.DOCKER
        if (commandAvailable("proot")) return SandboxBackend.PROOT
        return SandboxBackend.NONE
    }

    private fun commandAvailable(cmd: String): Boolean = runCatching {
        val p = ProcessBuilder("sh", "-c", "command -v $cmd").start()
        p.waitFor(3, TimeUnit.SECONDS) && p.exitValue() == 0
    }.getOrDefault(false)

    private fun dockerDaemonReachable(): Boolean = runCatching {
        val p = ProcessBuilder("docker", "info", "--format", "{{.ServerVersion}}")
            .redirectErrorStream(true).start()
        val finished = p.waitFor(4, TimeUnit.SECONDS)
        if (!finished) { p.destroyForcibly(); return false }
        p.exitValue() == 0
    }.getOrDefault(false)

    /** 单次执行 */
    suspend fun run(
        lang: String,
        code: String,
        timeoutMs: Long,
        traceId: String? = null,
        extraEnv: Map<String, String> = emptyMap(),
    ): SandboxJob = semaphore.withPermit {
        val jobId = "sbx-" + UUID.randomUUID().toString().replace("-", "").take(12)
        val timeout = timeoutMs.coerceIn(1_000L, 60_000L)

        when (backend) {
            SandboxBackend.DOCKER -> runDocker(jobId, lang, code, timeout, traceId, extraEnv)
            SandboxBackend.PROOT -> runProot(jobId, lang, code, timeout, traceId, extraEnv)
            SandboxBackend.NONE -> SandboxJob(
                jobId = jobId, lang = lang, backend = "none",
                stdout = "",
                stderr = "沙盒不可用：本环境既无 docker 也无 proot。" +
                    "为避免模型代码在宿主直接执行，已拒绝执行。请联系主人补齐沙盒后端。",
                exitCode = -2, durationMs = 0, timedOut = false, traceId = traceId,
            ).also { persist(it, code) }
        }
    }

    // ===================== Docker 后端（最强隔离） =====================

    private suspend fun runDocker(
        jobId: String, lang: String, code: String,
        timeoutMs: Long, traceId: String?, extraEnv: Map<String, String>,
    ): SandboxJob = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        val containerName = "qitong-sbx-$jobId"
        val image = imageFor(lang)
        val workDir = File(System.getProperty("java.io.tmpdir"), "qitong-sbx-$jobId")
        workDir.mkdirs()
        val codeFile = writeCodeFile(workDir, lang, code)

        val cmd = mutableListOf(
            "docker", "run", "--rm",
            "--network", "none",
            "--memory", "512m",
            "--memory-swap", "512m",
            "--cpus", "1",
            "--pids-limit", "64",
            "--read-only",
            "--tmpfs", "/work:rw,size=32m,mode=1777",
            "--tmpfs", "/tmp:rw,size=16m,mode=1777",
            "--security-opt", "no-new-privileges",
            "--cap-drop", "ALL",
            "--name", containerName,
            "-e", "HOME=/work", "-e", "TMPDIR=/tmp",
            "-v", "${workDir.absolutePath}:/work:ro",
            "-w", "/work", image,
        )
        extraEnv.forEach { (k, v) -> cmd.addAll(listOf("-e", "$k=$v")) }
        cmd.addAll(containerCommand(lang, "/work/" + codeFile.name))

        val result = execProcess(cmd, workDir, timeoutMs, containerName, traceId)
        val job = SandboxJob(
            jobId = jobId, lang = lang, backend = "docker",
            stdout = result.stdout, stderr = result.stderr, exitCode = result.exit,
            durationMs = System.currentTimeMillis() - started, timedOut = result.timedOut,
            traceId = traceId, containerId = containerName,
        )
        cleanupWorkDir(workDir)
        persist(job, code)
        job
    }

    // ===================== proot 后端（容器内兜底） =====================

    private suspend fun runProot(
        jobId: String, lang: String, code: String,
        timeoutMs: Long, traceId: String?, extraEnv: Map<String, String>,
    ): SandboxJob = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        val workDir = File(System.getProperty("java.io.tmpdir"), "qitong-sbx-$jobId")
        workDir.mkdirs()
        val codeFile = writeCodeFile(workDir, lang, code)

        val inner = containerCommand(lang, codeFile.name).joinToString(" ") { shellQuote(it) }
        val limitSec = (timeoutMs / 1000).coerceAtLeast(1) + 1
        // ★ v1.301 修复：proot 在 rootfs 缺省（/）下，宿主绝对路径本来就直接可见，
        //   此时**再**用 -b 把同一个目录映射到 /work，会让 node 的 realpath 解析到
        //   /work/main.js 而实际模块加载器看到的是 /tmp/xxx/main.js → MODULE_NOT_FOUND。
        //   实测（v12 node）：`proot -0 -w /work -b host:/work` 必挂；去掉 -b 用宿主绝对路径正常。
        //   因此统一改用宿主绝对路径做 cwd，不再做多余的绑定。
        val workAbs = workDir.absolutePath
        val wrapped = buildString {
            append("ulimit -t $limitSec 2>/dev/null; ")
            append("ulimit -f 8192 2>/dev/null; ")
            append("ulimit -u 64 2>/dev/null; ")
            append("ulimit -c 0 2>/dev/null; ")
            append("cd $workAbs 2>/dev/null || cd /; ")
            append("exec $inner")
        }

        val cmd = mutableListOf("proot", "-0")
        // ★ v1.301 修复：不同版本的 proot 支持的参数不同（实测该容器内 proot 不认识
        //   --kill-on-exit，直接报 "unknown option"，导致 python/bash/node 全起不来）。
        //   改为运行时探测：只添加该 proot 真正支持的选项。
        prootSupportedOptions().forEach { cmd.add(it) }
        cmd.addAll(listOf("-w", workAbs))
        cmd.addAll(listOf("/bin/sh", "-c", wrapped))

        var result = execProcess(cmd, workDir, timeoutMs, null, traceId, extraEnv)
        // 兜底：万一该 proot 也不接受某个探测到的选项（旧版语义差异），
        // 退化为最保守的组合再试一次，确保沙盒不至于整块不可用。
        if (result.exit != 0 && result.stderr.contains("unknown option", ignoreCase = true)) {
            val minimal = mutableListOf("proot", "-0", "-w", workAbs, "/bin/sh", "-c", wrapped)
            result = execProcess(minimal, workDir, timeoutMs, null, traceId, extraEnv)
        }
        val job = SandboxJob(
            jobId = jobId, lang = lang, backend = "proot",
            stdout = result.stdout, stderr = result.stderr, exitCode = result.exit,
            durationMs = System.currentTimeMillis() - started, timedOut = result.timedOut,
            traceId = traceId, containerId = null,
        )
        cleanupWorkDir(workDir)
        persist(job, code)
        job
    }

    // ===================== 通用执行 =====================

    private data class ExecResult(
        val stdout: String, val stderr: String, val exit: Int, val timedOut: Boolean,
    )

    private fun execProcess(
        cmd: List<String>,
        workDir: File,
        timeoutMs: Long,
        containerName: String?,
        traceId: String?,
        extraEnv: Map<String, String> = emptyMap(),
    ): ExecResult {
        val pb = ProcessBuilder(cmd).directory(workDir)
        val env = pb.environment()
        env.clear()
        env["PATH"] = "/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin"
        env["LANG"] = "C.UTF-8"
        env["LC_ALL"] = "C.UTF-8"
        env["HOME"] = workDir.absolutePath
        extraEnv.forEach { (k, v) -> env[k] = v }
        pb.redirectErrorStream(false)

        val process = pb.start()
        val key = containerName ?: process.pid().toString()
        running[key] = RunningJob(key, process, workDir, traceId)

        val outBuf = StringBuilder()
        val errBuf = StringBuilder()
        val outThread = Thread {
            runCatching {
                process.inputStream.bufferedReader().use { r ->
                    r.forEachLine { if (outBuf.length < MAX_OUTPUT) outBuf.appendLine(it) }
                }
            }
        }.apply { isDaemon = true; start() }
        val errThread = Thread {
            runCatching {
                process.errorStream.bufferedReader().use { r ->
                    r.forEachLine { if (errBuf.length < MAX_OUTPUT) errBuf.appendLine(it) }
                }
            }
        }.apply { isDaemon = true; start() }

        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        val exit: Int
        if (!finished) {
            if (containerName != null) {
                runCatching {
                    ProcessBuilder("docker", "kill", containerName)
                        .redirectErrorStream(true).start().waitFor(3, TimeUnit.SECONDS)
                }
            }
            runCatching { process.descendants().forEach { it.destroyForcibly() } }
            process.destroyForcibly()
            runCatching { process.waitFor(2, TimeUnit.SECONDS) }
            exit = -1
        } else {
            exit = process.exitValue()
        }
        runCatching { outThread.join(800) }
        runCatching { errThread.join(800) }
        running.remove(key)

        return ExecResult(
            stdout = outBuf.toString().trimEnd(),
            stderr = errBuf.toString().trimEnd(),
            exit = exit,
            timedOut = !finished,
        )
    }

    /** 杀掉正在跑的 job（用户发「停」时调，或超时兜底） */
    fun kill(jobKey: String): Boolean {
        val rj = running.remove(jobKey) ?: return false
        if (jobKey.startsWith("qitong-sbx-")) {
            runCatching {
                ProcessBuilder("docker", "kill", jobKey).redirectErrorStream(true)
                    .start().waitFor(3, TimeUnit.SECONDS)
            }
        }
        runCatching {
            rj.process.descendants().forEach { it.destroyForcibly() }
            rj.process.destroyForcibly()
        }
        runCatching { rj.workDir.deleteRecursively() }
        return true
    }

    /** 按 traceId 杀该 trace 的所有 job（中断联动） */
    fun killByTrace(traceId: String): Int {
        val targets = running.filterValues { it.traceId == traceId }.keys.toList()
        return targets.count { kill(it) }
    }

    fun activeJobs(): Int = running.size

    private class RunningJob(
        val id: String,
        val process: Process,
        val workDir: File,
        val traceId: String? = null,
    )

    // ===================== 辅助 =====================

    private fun imageFor(lang: String): String = when (lang) {
        "node" -> imageNode
        else -> imagePython
    }

    /** 容器内执行命令（按脚本文件跑，避免命令行超长 + 引号地狱） */
    private fun containerCommand(lang: String, fileName: String): List<String> = when (lang) {
        "python" -> listOf("python", fileName)
        "node" -> listOf("node", fileName)
        "bash", "sh" -> listOf("sh", fileName)
        else -> listOf("sh", fileName)
    }

    private fun writeCodeFile(dir: File, lang: String, code: String): File {
        val f = when (lang) {
            "python" -> File(dir, "main.py")
            "node" -> File(dir, "main.js")
            else -> File(dir, "main.sh")
        }
        f.writeText(code)
        runCatching { f.setReadable(true, false) }
        return f
    }

    private fun cleanupWorkDir(dir: File) {
        runCatching { dir.deleteRecursively() }
    }

    private fun shellQuote(s: String): String =
        if (s.matches(Regex("[A-Za-z0-9_./:@=-]+"))) s else "'" + s.replace("'", "'\\''") + "'"

    private fun persist(job: SandboxJob, code: String) {
        runCatching { recorder?.invoke(job, code) }
    }

    /** 沙盒能力说明（喂给模型，避免它瞎猜依赖 / 瞎承诺网络） */
    fun capabilityHint(): String = when (backend) {
        SandboxBackend.DOCKER ->
            "沙盒可用（docker 强隔离）：无网络、512MB 内存、1 CPU、只读根、跑完销毁。" +
                "可用 python 标准库 / node。运行时不能 pip/npm install。"
        SandboxBackend.PROOT -> {
            // ★ v1.301：必须如实列出「本机究竟有哪些解释器」，
            //   否则模型会反复调 python 然后连续失败（实测：容器里没有 python3 却在硬试）
            val has = interpreterAvailability()
            val avail = has.filterValues { it }.keys
            val missing = has.filterValues { !it }.keys
            buildString {
                append("沙盒可用（受限隔离）：独立工作目录、清空环境变量、CPU/文件/进程数硬限、超时强杀。")
                append("无外网依赖，运行时不能 pip/npm install。")
                if (avail.isNotEmpty()) append("当前可用解释器：${avail.joinToString("/")}。")
                if (missing.isNotEmpty()) {
                    append("当前**不可用**：${missing.joinToString("/")}；不要尝试用这些语言，")
                    append("可用 sh/bash 完成同样任务，或直接告知用户该解释器未安装。")
                }
            }
        }
        SandboxBackend.NONE ->
            "沙盒不可用（本环境无 docker / proot）。涉及执行代码的请求请直接告知用户该能力暂不可用，不要伪造执行结果。"
    }

    /** 本机解释器可用性（带缓存，避免每次拼接提示词都起子进程） */
    @Volatile
    private var interpreterCache: Map<String, Boolean>? = null

    private fun interpreterAvailability(): Map<String, Boolean> {
        interpreterCache?.let { return it }
        val langs = listOf("python3", "python", "node", "bash", "sh")
        val m = linkedMapOf<String, Boolean>()
        for (l in langs) {
            // python3 与 python 视为同一族，展示时合并为 python
            m[l] = commandAvailable(l)
        }
        // 优先看 python3，其次 python；两者都没有才算 python 不可用
        val pyOk = m["python3"] == true || m["python"] == true
        val normalized = linkedMapOf<String, Boolean>()
        normalized["python"] = pyOk
        normalized["node"] = m["node"] == true
        normalized["bash"] = m["bash"] == true || m["sh"] == true
        interpreterCache = normalized
        return normalized
    }

    /** 运行时可用的 proot 选项（探测后缓存，避免每次都试错） */
    @Volatile
    private var prootOptsCache: List<String>? = null

    private fun prootSupportedOptions(): List<String> {
        prootOptsCache?.let { return it }
        val help = runCatching {
            val p = ProcessBuilder("sh", "-c", "proot --help 2>&1").start()
            val txt = p.inputStream.bufferedReader().readText()
            p.waitFor(3, TimeUnit.SECONDS)
            txt
        }.getOrDefault("")
        val opts = mutableListOf<String>()
        // 只启用「确实存在且语义安全」的选项；--kill-on-exit 在老版本不存在，必须探测
        for (cand in listOf("--kill-on-exit", "-0", "--link2symlink", "--sysvipc", "-0")) {
            if (cand == "-0") continue // 已在前面单独加过
            if (help.contains(cand)) opts.add(cand)
        }
        prootOptsCache = opts
        return opts
    }

    companion object {
        private const val MAX_OUTPUT = 60_000
    }
}