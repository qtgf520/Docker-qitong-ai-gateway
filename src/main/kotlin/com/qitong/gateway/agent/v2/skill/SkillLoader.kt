/*
 * Agent V2 · 技能模型 + 加载器
 *
 * 目录即技能：
 *   skills/
 *     weather/
 *       SKILL.md      ← frontmatter + 说明正文
 *       run.py        ← 可选，技能脚本（丢沙盒跑）
 *
 * SKILL.md 格式：
 *   ---
 *   name: weather
 *   desc: 查天气
 *   trigger: 天气|气温|下雨
 *   perm: member
 *   risk: low
 *   ---
 *   # 说明正文，作为技能 prompt 注入
 *   调用方式：跑 run.py 传城市名……
 *
 * 新增技能 = 丢一个目录，重启即生效，不改 Kotlin 主流程。
 */
package com.qitong.gateway.agent.v2.skill

import com.qitong.gateway.agent.v2.pipeline.Perm
import com.qitong.gateway.agent.v2.tool.Risk
import java.io.File

data class Skill(
    val name: String,
    val desc: String,
    /** 触发正则（可空）；命中才注入提示，避免技能多了撑爆 prompt */
    val trigger: String? = null,
    val perm: Perm = Perm.MEMBER,
    val risk: Risk = Risk.LOW,
    val allowedTools: List<String> = emptyList(),
    /** 说明正文（注入 prompt） */
    val body: String,
    /** 技能目录绝对路径 */
    val dir: String,
    /** 入口脚本名（如 run.py） */
    val script: String? = null,
) {
    /** 触发词是否命中 */
    fun matches(text: String): Boolean {
        val t = trigger ?: return false
        return runCatching { Regex(t).containsMatchIn(text) }.getOrDefault(false)
    }
}

class SkillLoader(private val skillsRoot: File) {

    fun loadAll(): List<Skill> =
        skillsRoot.listFiles()
            ?.filter { it.isDirectory }
            ?.mapNotNull { loadOne(it) }
            ?: emptyList()

    private fun loadOne(dir: File): Skill? {
        val md = File(dir, "SKILL.md").takeIf { it.exists() } ?: return null
        val text = runCatching { md.readText() }.getOrNull() ?: return null
        val (front, body) = splitFrontMatter(text) ?: return null
        val map = parseSimpleYaml(front)
        val script = dir.listFiles()?.firstOrNull {
            it.name.endsWith(".py") || it.name.endsWith(".js") || it.name.endsWith(".sh")
        }?.name
        return Skill(
            name = map["name"] ?: dir.name,
            desc = map["desc"] ?: "",
            trigger = map["trigger"],
            perm = map["perm"]?.let {
                runCatching { enumValueOf<Perm>(it.uppercase()) }.getOrNull()
            } ?: Perm.MEMBER,
            risk = map["risk"]?.let {
                runCatching { enumValueOf<Risk>(it.uppercase()) }.getOrNull()
            } ?: Risk.LOW,
            allowedTools = map["allowed_tools"]?.let { parseList(it) } ?: emptyList(),
            body = body.trim(),
            dir = dir.absolutePath,
            script = script,
        )
    }

    /** 拆 --- frontmatter --- 与正文 */
    private fun splitFrontMatter(text: String): Pair<String, String>? {
        val t = text.trimStart()
        if (!t.startsWith("---")) return null
        val end = t.indexOf("---", 3)
        if (end < 0) return null
        return t.substring(3, end) to t.substring(end + 3)
    }

    /** 极简 YAML：key: value（含 [a, b] 列表） */
    private fun parseSimpleYaml(yaml: String): Map<String, String> =
        yaml.lineSequence()
            .mapNotNull { line ->
                val s = line.trim()
                if (s.isEmpty() || s.startsWith("#")) return@mapNotNull null
                val idx = s.indexOf(':')
                if (idx < 0) null
                else s.substring(0, idx).trim() to s.substring(idx + 1).trim().trim('"', '\'')
            }
            .toMap()

    private fun parseList(s: String): List<String> =
        s.trim().removePrefix("[").removeSuffix("]")
            .split(",").map { it.trim().trim('"', '\'') }.filter { it.isNotEmpty() }
}