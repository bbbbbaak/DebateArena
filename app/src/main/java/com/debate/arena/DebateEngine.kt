package com.debate.arena

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 双AI对抗辩论引擎（纯 Kotlin，无 Chaquopy）
 * 移植自 main.py，完整实现：
 *  - 5 路密钥轮换（429/401/404/空回复自动切换）
 *  - 备用模型池 + 空回复/乱码检测重试
 *  - 6 大战场维度轮换 + 累积对抗
 *  - 禁词提示词 + 裁判三段式
 */
object DebateEngine {

    private const val MODEL_PRO = "DeepSeek-V4.1-Flash"
    private const val MODEL_CON = "Qwen3.8-Flash-Next"
    private const val MODEL_JUDGE = "Gemma-4-31B-IT"

    private val BACKUP_POOL = listOf(
        "DeepSeek-V4-Flash",
        "Qwen3.8-27B",
        "Qwen4-35B-A3B",
        "Hy4-flash",
    )

    private val BATTLE = listOf(
        "经济成本与商业落地可行性",
        "技术成熟度与工程可用性",
        "社会伦理与法律合规风险",
        "能源消耗与气候环境影响",
        "产业链自主可控与地缘博弈",
        "短期收益与长期演进路径",
    )

    private const val TEMPERATURE = 0.95
    private const val TOP_P = 0.95
    private const val PRESENCE_PENALTY = 0.55
    private const val FREQUENCY_PENALTY = 0.15
    private const val TIMEOUT_SEC = 180L
    private const val MAX_RETRY = 3

    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(TIMEOUT_SEC, TimeUnit.SECONDS)
            .readTimeout(TIMEOUT_SEC, TimeUnit.SECONDS)
            .writeTimeout(TIMEOUT_SEC, TimeUnit.SECONDS)
            .build()
    }

    private val A_SYS = """
你是一名顶级辩论赛的正方辩手，立场坚定地为议题正方辩护。
当前议题立场：正方（甲）。
硬性规则（必须逐条遵守）：
1. 你每轮的发言，第一句必须复述反方上一轮最锋利的问题，并正面回答它。
2. 全程禁用以下措辞：你说得对 / 有道理 / 我同意 / 确实 / 某种程度上 / 这取决于 / 不可否认 / 当然 / 必须指出。
3. 每轮必须给出1-2个可核数字，数字须指明统计口径，或明确标注"估算"；禁止虚构任何真实人名。
4. 每轮必须引入一个对方此前没有触碰过的新角度，不得用"生态/赋能/升级"这类空词收尾。

本轮主线维度：由系统注入，请围绕该维度展开，但不要脱离议题本身。""".trimIndent()

    private val B_SYS = """
你是一名顶级辩论赛的反方辩手，立场坚定地为议题反方辩护。
当前议题立场：反方（乙）。
硬性规则（必须逐条遵守）：
1. 你每轮的发言，第一句必须引用对方原话连续5个字（用中文引号"…"括起），并指出其中最薄弱的环节。
2. 全程禁用任何让步措辞：虽然 / 尽管 / 不可否认 / 某种程度上 / 你说得对 / 有道理。
3. 每轮必须给出1-2个可核数字（须指明口径或标注"估算"）。
4. 每轮必须点名追问对方上一轮回避掉的问题，且不许更换话题。
5. 对方一旦给出数字，你必须在当轮拆解它的统计口径、数据时效或"以偏概全"的毛病。

本轮主线维度：由系统注入，请围绕该维度展开，但不要脱离议题本身。""".trimIndent()

    private val JUDGE_SYS = """
你是辩论赛的主裁判，输出必须为中文，且只输出三段，不要任何寒暄或总起：
第一段【论证强度】：指名是"甲（正方）"还是"乙（反方）"论证更强，用一句理由。
第二段【致命漏洞】：指出输方最致命的逻辑漏洞，必须引用对方原话连续8个字（用引号括起）。
第三段【各自回避】：分别用一句指向具体内容，说明甲、乙各自回避了什么议题。
严格三段式，段内不要加序号以外的废话。""".trimIndent()

    // 乱码检测：非中英数符号占比 > 8%
    private fun isGarbage(text: String): Boolean {
        val stripped = text.replace(Regex("\\s+"), "")
        if (stripped.length < 4) return true
        val bad = stripped.count { ch ->
            !(ch.code in 0x4E00..0x9FFF || ch in 'A'..'Z' || ch in 'a'..'z' ||
                    ch in '0'..'9' || "，。！？、：；“”‘’（）《》-.,!?;:()\"'%℃±×/ \t".contains(ch))
        }
        return bad.toDouble() / stripped.length > 0.08
    }

    private data class Msg(val role: String, val content: String)

    // 单次调用，失败抛异常
    private fun chatOnce(baseUrl: String, apiKey: String, model: String,
                         messages: List<Msg>, maxTokens: Int): String {
        val url = baseUrl.trimEnd('/') + "/chat/completions"
        val msgArr = JSONArray()
        for (m in messages) {
            msgArr.put(JSONObject().put("role", m.role).put("content", m.content))
        }
        val body = JSONObject()
            .put("model", model)
            .put("messages", msgArr)
            .put("temperature", TEMPERATURE)
            .put("top_p", TOP_P)
            .put("presence_penalty", PRESENCE_PENALTY)
            .put("frequency_penalty", FREQUENCY_PENALTY)
            .put("max_tokens", maxTokens)
            .put("stream", false)

        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("Content-Type", "application/json")
            .post(body.toString().toRequestBody(JSON_MEDIA))
            .build()

        val resp = try {
            client.newCall(request).execute()
        } catch (e: IOException) {
            throw IllegalArgumentException("网络异常: ${e.message}")
        }

        val code = resp.code
        val respBody = resp.body?.string().orEmpty()
        if (code == 429 || code == 401 || code == 404) {
            throw IllegalArgumentException("HTTP $code (需要轮换密钥)")
        }
        if (code != 200) {
            throw IllegalArgumentException("HTTP $code: ${respBody.take(200)}")
        }
        val data = try {
            JSONObject(respBody)
        } catch (e: Exception) {
            throw IllegalArgumentException("响应不是合法 JSON")
        }
        return try {
            data.getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").getString("content")
        } catch (e: Exception) {
            throw IllegalArgumentException("响应缺少 choices/message/content 字段")
        }
    }

    // 带密钥轮换 + 空回复重试 + 备用模型池
    private fun chatWithRotation(baseUrl: String, keys: List<String>, model: String,
                                 messages: List<Msg>, maxTokens: Int): String {
        var lastErr = "未知错误"
        var keyIdx = 0
        val modelChain = buildList {
            add(model)
            addAll(BACKUP_POOL.filter { it != model })
        }

        for (m in modelChain) {
            for (tryIdx in 0 until MAX_RETRY) {
                val key = keys[keyIdx % keys.size]
                try {
                    val content = chatOnce(baseUrl, key, m, messages, maxTokens)
                    if (isGarbage(content)) {
                        throw IllegalArgumentException("空回复或乱码")
                    }
                    return content
                } catch (e: IllegalArgumentException) {
                    lastErr = e.message ?: "未知错误"
                    if (lastErr.contains("HTTP") || lastErr.contains("401") || lastErr.contains("404")) {
                        keyIdx += 1
                    }
                }
                Thread.sleep(600 + tryIdx * 400L)
            }
            keyIdx = 0
        }
        throw IllegalArgumentException("所有模型/密钥均失败，最后错误: $lastErr")
    }

    data class DebateResult(
        val ok: Boolean,
        val log: String,
        val result: String,
        val error: String?,
    )

    fun debate(topic: String, rounds: Int, baseUrl: String, keys: List<String>): DebateResult {
        val cleanKeys = keys.map { it.trim() }.filter { it.isNotEmpty() }
        if (baseUrl.isBlank()) return DebateResult(false, "", "", "Base URL 为空")
        if (cleanKeys.isEmpty()) return DebateResult(false, "", "", "至少需要 1 个 API Key")

        val log = StringBuilder()
        val resultLines = mutableListOf<String>()
        resultLines.add("# 双AI对抗辩论报告\n")
        resultLines.add("**议题：** $topic\n")
        resultLines.add("**轮数：** $rounds\n")
        resultLines.add("**正方（甲）：** $MODEL_PRO\n")
        resultLines.add("**反方（乙）：** $MODEL_CON\n")
        resultLines.add("**裁判：** $MODEL_JUDGE\n")
        resultLines.add("---\n")

        val proHistory = mutableListOf<Msg>()
        val conHistory = mutableListOf<Msg>()

        try {
            for (rnd in 1..rounds) {
                val dimension = BATTLE[(rnd - 1) % BATTLE.size]
                log.append("=== 第 $rnd 轮 | 主线维度：$dimension ===\n")

                // 正方发言
                val aMessages = mutableListOf(
                    Msg("system", A_SYS + "\n\n本轮主线维度：$dimension"),
                    Msg("user", "辩论议题：$topic"),
                )
                if (conHistory.isNotEmpty()) {
                    aMessages.add(Msg("assistant", conHistory.last().content))
                    aMessages.add(Msg("user", "请基于以上反方最新发言作答，第一句先复述并回应其最锋利的问题。"))
                } else {
                    aMessages.add(Msg("user", "请代表正方发表开场立论。"))
                }
                val proText = chatWithRotation(baseUrl, cleanKeys, MODEL_PRO, aMessages, 4000)
                proHistory.add(Msg("pro", proText))
                log.append("【甲｜正方】\n$proText\n")
                resultLines.add("## 第 $rnd 轮｜主线：$dimension\n")
                resultLines.add("### 甲（正方）\n\n$proText\n")

                // 反方发言
                val bMessages = mutableListOf(
                    Msg("system", B_SYS + "\n\n本轮主线维度：$dimension"),
                    Msg("user", "辩论议题：$topic"),
                    Msg("assistant", proHistory.last().content),
                    Msg("user", "请基于以上正方发言作答，第一句引用对方原话5字并指出最薄弱处，拆解其数字。"),
                )
                val conText = chatWithRotation(baseUrl, cleanKeys, MODEL_CON, bMessages, 4000)
                conHistory.add(Msg("con", conText))
                log.append("【乙｜反方】\n$conText\n")
                resultLines.add("### 乙（反方）\n\n$conText\n")
                resultLines.add("---\n")
            }

            // 裁判判决
            log.append("=== 裁判判决 ===\n")
            val jMessages = mutableListOf(
                Msg("system", JUDGE_SYS),
                Msg("user", "辩论议题：$topic"),
                Msg("user", "正方（甲）全部发言：\n" + proHistory.joinToString("\n\n") { it.content }),
                Msg("user", "反方（乙）全部发言：\n" + conHistory.joinToString("\n\n") { it.content }),
                Msg("user", "请给出三段式判决。"),
            )
            val verdict = chatWithRotation(baseUrl, cleanKeys, MODEL_JUDGE, jMessages, 1600)
            log.append("【裁判】\n$verdict\n")
            resultLines.add("## ⚖️ 裁判判决\n\n$verdict\n")

            return DebateResult(
                true,
                log.toString(),
                resultLines.joinToString("\n"),
                null,
            )
        } catch (e: Exception) {
            return DebateResult(false, log.toString(), resultLines.joinToString("\n"), e.message)
        }
    }
}
