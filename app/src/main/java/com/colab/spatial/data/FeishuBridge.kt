package com.colab.spatial.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class FeishuSettings(
    val webhookUrl: String = "",
    val docOrMeetingUrl: String = "https://www.feishu.cn/messenger/"
)

data class FeishuPushResult(
    val success: Boolean,
    val message: String,
    val uncertain: Boolean = false
)

data class ParsedFeishuEntry(
    val title: String,
    val body: String,
    val kind: NodeKind
)

/** Shared Space external intents and outbound Feishu card delivery. */
object FeishuBridge {
    private const val PREF_NAME = "colab_feishu_v1"
    private const val KEY_WEBHOOK = "webhook_url"
    private const val KEY_DOC_URL = "doc_meeting_url"
    private val FEISHU_PACKAGES = listOf("com.ss.android.lark", "com.larksuite.suite")

    fun loadSettings(context: Context): FeishuSettings {
        val sp = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return FeishuSettings(
            webhookUrl = sp.getString(KEY_WEBHOOK, "").orEmpty(),
            docOrMeetingUrl = sp.getString(KEY_DOC_URL, "https://www.feishu.cn/messenger/")
                .orEmpty()
                .ifBlank { "https://www.feishu.cn/messenger/" }
        )
    }

    fun saveSettings(context: Context, settings: FeishuSettings) {
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_WEBHOOK, settings.webhookUrl.trim())
            .putString(KEY_DOC_URL, settings.docOrMeetingUrl.trim().ifBlank { "https://www.feishu.cn/messenger/" })
            .apply()
    }

    fun isWebLink(value: String): Boolean = runCatching {
        val url = java.net.URI(value.trim())
        url.scheme in setOf("http", "https") && !url.host.isNullOrBlank() && url.userInfo == null
    }.getOrDefault(false)

    fun openExternalBrowser(context: Context, rawUrl: String): String {
        if (!isWebLink(rawUrl)) return "链接无效"
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(rawUrl.trim())).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            selector = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_BROWSER)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return if (runCatching { context.startActivity(intent) }.isSuccess) "已请求打开外部浏览器"
        else "本机未找到可用的浏览器"
    }

    fun launchFeishuWindow(context: Context, targetUrl: String? = null): String {
        for (pkg in FEISHU_PACKAGES) {
            val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: continue
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (runCatching { context.startActivity(intent) }.isSuccess) return "已请求打开飞书客户端"
        }
        return openExternalBrowser(context, targetUrl ?: "https://www.feishu.cn/messenger/")
    }

    // These field names can also map to an authenticated Bitable record writer.
    fun deliveryFields(node: WorkspaceNode) = linkedMapOf(
        "标题" to node.title, "负责人" to node.author.ifBlank { "待指定" },
        "截止时间" to node.dueDate.ifBlank { "待确定" }, "来源节点 ID" to (node.parentId ?: node.id),
        "交付节点 ID" to node.id
    )

    fun deliveryMarkdown(node: WorkspaceNode): String =
        deliveryFields(node).entries.joinToString("\n") { (name, value) -> "**$name** · $value" } +
            "\n\n" + node.body.take(2200)

    fun isWebhook(value: String): Boolean = runCatching {
        val uri = java.net.URI(value.trim())
        uri.scheme == "https" && uri.host in setOf("open.feishu.cn", "open.larksuite.com") &&
            uri.userInfo == null && uri.port in setOf(-1, 443) &&
            uri.rawPath.startsWith("/open-apis/bot/v2/hook/") && uri.rawPath.substringAfterLast('/').isNotBlank()
    }.getOrDefault(false)

    internal fun webhookResult(http: Int, body: String): FeishuPushResult {
        val code = runCatching {
            JSONObject(body).let { response ->
                if (response.has("code")) response.getInt("code")
                else response.optInt("StatusCode", Int.MIN_VALUE)
            }
        }.getOrDefault(Int.MIN_VALUE)
        return when {
            http in 200..299 && code == 0 -> FeishuPushResult(true, "飞书已接受交互卡片")
            http in 400..499 || (http in 200..299 && code != Int.MIN_VALUE) ->
                FeishuPushResult(false, "飞书拒绝发送（HTTP $http，业务码 ${if (code == Int.MIN_VALUE) "未知" else code}）")
            else -> FeishuPushResult(false, "飞书返回结果不明确，请核对群消息（HTTP $http）", uncertain = true)
        }
    }

    suspend fun deliverCard(settings: FeishuSettings, node: WorkspaceNode, key: String): FeishuPushResult =
        pushCardToFeishuGroup(settings.webhookUrl, node.title, deliveryMarkdown(node), "交付编号 $key")

    suspend fun pushCardToFeishuGroup(
        webhookUrl: String,
        title: String,
        markdownContent: String,
        projectSummary: String
    ): FeishuPushResult = withContext(Dispatchers.IO) {
        val urlStr = webhookUrl.trim()
        if (!isWebhook(urlStr)) {
            return@withContext FeishuPushResult(
                success = false,
                message = "请先填入有效的飞书群机器人 Webhook（以 https://open.feishu.cn/ 开头）"
            )
        }

        runCatching {
            val cardPayload = JSONObject().apply {
                put("msg_type", "interactive")
                put("card", JSONObject().apply {
                    put("header", JSONObject().apply {
                        put("template", "blue")
                        put("title", JSONObject().apply {
                            put("tag", "plain_text")
                            put("content", "Co-Lab Spatial · $title")
                        })
                    })
                    put("elements", JSONArray().apply {
                        put(JSONObject().apply {
                            put("tag", "div")
                            put("text", JSONObject().apply {
                                put("tag", "lark_md")
                                put("content", markdownContent)
                            })
                        })
                        put(JSONObject().apply { put("tag", "hr") })
                        put(JSONObject().apply {
                            put("tag", "note")
                            put("elements", JSONArray().apply {
                                put(JSONObject().apply {
                                    put("tag", "plain_text")
                                    put("content", "来自 PICO Spatial 多窗口工作台 · $projectSummary")
                                })
                            })
                        })
                    })
                })
            }

            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                instanceFollowRedirects = false
                connectTimeout = 8000
                readTimeout = 15000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            try {
                conn.outputStream.use { it.write(cardPayload.toString().toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val response = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText() }.orEmpty()
                webhookResult(code, response)
            } finally {
                conn.disconnect()
            }
        }.getOrElse {
            FeishuPushResult(false, "连接中断，发送结果待核对。请检查群消息和网络。", uncertain = true)
        }
    }

    /**
     * 将飞书会议纪要 / 群聊记录按行智能拆解为 Co-Lab 画布节点（决策 / 任务 / 观点）
     */
    fun parseFeishuTranscriptToNodes(rawText: String): List<ParsedFeishuEntry> {
        val lines = rawText.lines()
            .map { it.trim().removePrefix("-").removePrefix("•").trim() }
            .filter { it.length >= 4 }

        if (lines.isEmpty()) return emptyList()

        return lines.take(4).map { line ->
            val kind = when {
                line.contains("决定") || line.contains("共识") || line.contains("确定") || line.contains("通过") -> NodeKind.DECISION
                line.contains("待办") || line.contains("负责") || line.contains("截止") || line.contains("任务") || line.contains("TODO", ignoreCase = true) -> NodeKind.TASK
                line.contains("讨论") || line.contains("争议") || line.contains("建议") -> NodeKind.DISCUSSION
                else -> NodeKind.IDEA
            }
            val splitIdx = line.indexOfFirst { it == '：' || it == ':' }
            val title = if (splitIdx in 2..18) line.substring(0, splitIdx).trim() else line.take(16)
            val body = "【来源：飞书会议/群聊同步】$line"
            ParsedFeishuEntry(title = title, body = body, kind = kind)
        }
    }

    val sampleFeishuTranscript: String = """
        决定：PICO 空间演示采用共享多窗口模式，与飞书会议同屏共存
        建议：右侧飞书窗同步实时讨论，中间世界画布自动沉淀关键节点
        待办：周野负责在周五前整理飞书云文档里的用户访谈摘录
    """.trimIndent()
}
