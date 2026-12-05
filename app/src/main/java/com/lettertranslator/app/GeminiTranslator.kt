package com.lettertranslator.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

enum class TranslationDirection(val label: String) {
    AUTO("Auto (SI ↔ EN)"),
    SI_TO_EN("සිංහල → English"),
    EN_TO_SI("English → සිංහල")
}

object GeminiTranslator {

    private fun buildInstruction(direction: TranslationDirection): String {
        val dirPrompt = when (direction) {
            TranslationDirection.AUTO ->
                "Detect whether the letter/text is in Sinhala or English. " +
                "If it is in Sinhala, translate the entire letter accurately into natural, formal English. " +
                "If it is in English, translate the entire letter accurately into natural, formal Sinhala."
            TranslationDirection.SI_TO_EN ->
                "Translate the entire Sinhala letter/text accurately into natural, formal English."
            TranslationDirection.EN_TO_SI ->
                "Translate the entire English letter/text accurately into natural, formal Sinhala."
        }
        return "$dirPrompt Preserve the letter structure (dates, greetings, paragraphs, sign-off). " +
            "Return ONLY the translated letter text without extra commentary."
    }

    fun translateText(
        apiKey: String,
        text: String,
        direction: TranslationDirection
    ): Result<String> {
        val parts = JSONArray().apply {
            put(JSONObject().put("text", "${buildInstruction(direction)}\n\nText:\n$text"))
        }
        return callGemini(apiKey, parts)
    }

    fun translateFile(
        context: Context,
        apiKey: String,
        uri: Uri,
        mimeType: String,
        direction: TranslationDirection
    ): Result<String> {
        return try {
            if (mimeType.startsWith("text/")) {
                val content = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                    ?: return Result.failure(Exception("Could not read text file"))
                return translateText(apiKey, content, direction)
            }

            val (finalMime, bytes) = if (mimeType.startsWith("image/")) {
                val rawBytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: return Result.failure(Exception("Could not read image"))
                val bmp = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size)
                    ?: return Result.failure(Exception("Invalid image file"))
                val scaled = scaleBitmap(bmp, 1600)
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
                "image/jpeg" to out.toByteArray()
            } else {
                val rawBytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: return Result.failure(Exception("Could not read file"))
                if (rawBytes.size > 15 * 1024 * 1024) {
                    return Result.failure(Exception("File too large (max 15 MB)"))
                }
                mimeType to rawBytes
            }

            val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            val parts = JSONArray().apply {
                put(JSONObject().put("text", buildInstruction(direction)))
                put(
                    JSONObject().put(
                        "inline_data",
                        JSONObject()
                            .put("mime_type", finalMime)
                            .put("data", b64)
                    )
                )
            }
            callGemini(apiKey, parts)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun scaleBitmap(bmp: Bitmap, maxDim: Int): Bitmap {
        val w = bmp.width
        val h = bmp.height
        if (w <= maxDim && h <= maxDim) return bmp
        val ratio = minOf(maxDim.toFloat() / w, maxDim.toFloat() / h)
        return Bitmap.createScaledBitmap(bmp, (w * ratio).toInt(), (h * ratio).toInt(), true)
    }

    private fun callGemini(apiKey: String, parts: JSONArray): Result<String> {
        val candidates = listOf("gemini-2.5-flash", "gemini-3.5-flash", "gemini-2.0-flash")
        var lastError = "Unknown error"

        for (model in candidates) {
            val res = postGenerateContent(apiKey, model, parts)
            if (res.isSuccess) return res
            val msg = res.exceptionOrNull()?.message ?: ""
            lastError = msg
            if (!msg.contains("404")) {
                return res
            }
        }

        // Auto-discover latest flash model if hardcoded names returned 404
        val discovered = findLatestFlashModel(apiKey)
        if (discovered != null) {
            return postGenerateContent(apiKey, discovered, parts)
        }
        return Result.failure(Exception(lastError))
    }

    private fun findLatestFlashModel(apiKey: String): String? {
        return try {
            val url = URL("https://generativelanguage.googleapis.com/v1beta/models?key=$apiKey")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10000
                readTimeout = 10000
            }
            if (conn.responseCode != 200) return null
            val body = BufferedReader(InputStreamReader(conn.inputStream)).readText()
            val models = JSONObject(body).optJSONArray("models") ?: return null
            for (i in 0 until models.length()) {
                val m = models.getJSONObject(i)
                val name = m.optString("name").removePrefix("models/")
                val methods = m.optJSONArray("supportedGenerationMethods")?.toString() ?: ""
                if (name.contains("flash") && !name.contains("image") && methods.contains("generateContent")) {
                    return name
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun postGenerateContent(apiKey: String, model: String, parts: JSONArray): Result<String> {
        return try {
            val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey")
            val payload = JSONObject().put(
                "contents",
                JSONArray().put(JSONObject().put("parts", parts))
            )
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                doOutput = true
                connectTimeout = 25000
                readTimeout = 45000
            }
            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = BufferedReader(InputStreamReader(stream)).readText()

            if (code !in 200..299) {
                val errMsg = runCatching {
                    JSONObject(body).getJSONObject("error").getString("message")
                }.getOrDefault("HTTP $code")
                return Result.failure(Exception("HTTP $code: $errMsg"))
            }

            val json = JSONObject(body)
            val text = json.getJSONArray("candidates")
                .getJSONObject(0)
                .getJSONObject("content")
                .getJSONArray("parts")
                .getJSONObject(0)
                .getString("text")
            Result.success(text.trim())
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
