/*
 * Agent V2 · 沙盒 Job 模型
 */
package com.qitong.gateway.agent.v2.sandbox

/** 一次沙盒执行的结果 */
data class SandboxJob(
    val jobId: String,
    val lang: String,
    val backend: String,       // docker / proot / none
    val stdout: String,
    val stderr: String,
    val exitCode: Int,
    val durationMs: Long,
    val timedOut: Boolean = false,
    val traceId: String? = null,
    val containerId: String? = null, // docker 容器名 / proot 目录（kill 用）
) {
    val succeeded: Boolean get() = exitCode == 0 && !timedOut

    /** 给模型看的观察结果（stdout 优先，失败看 stderr） */
    fun observe(): String = buildString {
        appendLine("exit=$exitCode ${if (timedOut) "(超时被杀) " else ""}[backend=$backend]")
        if (stdout.isNotBlank()) appendLine(stdout.trimEnd())
        if (stderr.isNotBlank()) append("[stderr] " + stderr.trimEnd())
    }.trim()
}