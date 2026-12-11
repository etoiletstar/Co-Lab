package com.colab.spatial.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

internal object EcnuClient {
    suspend fun complete(key: String, model: String, instruction: String, input: String): String? =
        withContext(Dispatchers.IO) {
            val connection = URL("https://chat.ecnu.edu.cn/open/api/v1/chat/completions")
                .openConnection() as HttpURLConnection
            try {
                connection.requestMethod = "POST"
                connection.connectTimeout = 5000
                connection.readTimeout = 12000
                connection.instanceFollowRedirects = false
                connection.doOutput = true
                connection.setRequestProperty("Authorization", "Bearer $key")
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                val messages = JSONArray()
                    .put(JSONObject().put("role", "system").put("content", instruction))
                    .put(JSONObject().put("role", "user").put("content", input))
                val payload = JSONObject().put("model", model).put("messages", messages).put("max_tokens", 600)
                connection.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
                if (connection.responseCode !in 200..299) return@withContext null
                val reply = connection.inputStream.use { it.readNBytes(128 * 1024).toString(Charsets.UTF_8) }
                JSONObject(reply).getJSONArray("choices").getJSONObject(0).getJSONObject("message")
                    .optString("content").trim().take(4000).takeIf { it.isNotBlank() }
            } catch (_: java.io.IOException) {
                null
            } catch (_: org.json.JSONException) {
                null
            } finally {
                connection.disconnect()
            }
        }
}
