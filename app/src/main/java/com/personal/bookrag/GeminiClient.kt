package com.personal.bookrag

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

data class PermanentBook(
    val resourceName: String,
    val displayName: String
)

data class ChatTurn(
    val role: String, // "user" or "model"
    val text: String
)

object GeminiClient {

    fun getOrCreatePermanentStore(apiKey: String, cachedStoreName: String?): String {
        if (!cachedStoreName.isNullOrEmpty()) {
            val checkUrl = URL("https://generativelanguage.googleapis.com/v1beta/$cachedStoreName?key=$apiKey")
            val checkConn = (checkUrl.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15000
                readTimeout = 15000
            }
            if (checkConn.responseCode == 200) {
                return cachedStoreName
            }
        }

        val url = URL("https://generativelanguage.googleapis.com/v1beta/fileSearchStores?key=$apiKey")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            doOutput = true
            connectTimeout = 20000
            readTimeout = 20000
        }

        val payload = JSONObject().apply {
            put("displayName", "Personal_Permanent_Library")
        }

        OutputStreamWriter(conn.outputStream, "UTF-8").use {
            it.write(payload.toString())
            it.flush()
        }

        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = BufferedReader(InputStreamReader(stream, "UTF-8")).use { it.readText() }
        if (code !in 200..299) throw Exception("Store creation failed ($code): $text")

        return JSONObject(text).getString("name")
    }

    fun uploadToPermanentStore(
        apiKey: String,
        storeName: String,
        displayName: String,
        mimeType: String,
        inputStream: InputStream
    ) {
        val fileBytes = inputStream.readBytes()

        val uploadUrl = URL("https://generativelanguage.googleapis.com/upload/v1beta/files?uploadType=media&key=$apiKey")
        val uploadConn = (uploadUrl.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            setRequestProperty("Content-Type", mimeType)
            setRequestProperty("X-Goog-Upload-Protocol", "raw")
            doOutput = true
            connectTimeout = 30000
            readTimeout = 60000
        }
        uploadConn.outputStream.use { it.write(fileBytes); it.flush() }

        val upCode = uploadConn.responseCode
        val upStream = if (upCode in 200..299) uploadConn.inputStream else uploadConn.errorStream
        val upText = BufferedReader(InputStreamReader(upStream, "UTF-8")).use { it.readText() }
        if (upCode !in 200..299) throw Exception("File upload failed ($upCode): $upText")

        val tempFileName = JSONObject(upText).getJSONObject("file").getString("name")

        val importUrl = URL("https://generativelanguage.googleapis.com/v1beta/$storeName:importFile?key=$apiKey")
        val importConn = (importUrl.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            doOutput = true
            connectTimeout = 30000
            readTimeout = 60000
        }
        val importPayload = JSONObject().apply {
            put("fileName", tempFileName)
            put("customMetadata", JSONArray().put(JSONObject().apply {
                put("key", "book_title")
                put("stringValue", displayName)
            }))
        }
        OutputStreamWriter(importConn.outputStream, "UTF-8").use {
            it.write(importPayload.toString())
            it.flush()
        }

        val impCode = importConn.responseCode
        val impStream = if (impCode in 200..299) importConn.inputStream else importConn.errorStream
        val impText = BufferedReader(InputStreamReader(impStream, "UTF-8")).use { it.readText() }
        if (impCode !in 200..299) throw Exception("Permanent indexing failed ($impCode): $impText")
    }

    fun listStoredBooks(apiKey: String, storeName: String): List<PermanentBook> {
        val url = URL("https://generativelanguage.googleapis.com/v1beta/$storeName/documents?key=$apiKey")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 20000
            readTimeout = 20000
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = BufferedReader(InputStreamReader(stream, "UTF-8")).use { it.readText() }
        if (code !in 200..299) return emptyList()

        val result = mutableListOf<PermanentBook>()
        val root = JSONObject(text)
        if (!root.has("documents")) return result

        val docs = root.getJSONArray("documents")
        for (i in 0 until docs.length()) {
            val doc = docs.getJSONObject(i)
            val resName = doc.getString("name")
            var title = doc.optString("displayName", resName.substringAfterLast("/"))
            if (doc.has("customMetadata")) {
                val meta = doc.getJSONArray("customMetadata")
                for (j in 0 until meta.length()) {
                    val m = meta.getJSONObject(j)
                    if (m.optString("key") == "book_title") {
                        title = m.optString("stringValue", title)
                    }
                }
            }
            result.add(PermanentBook(resName, title))
        }
        return result
    }

    fun deleteStoredBook(apiKey: String, documentResourceName: String) {
        val url = URL("https://generativelanguage.googleapis.com/v1beta/$documentResourceName?force=true&key=$apiKey")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "DELETE"
            connectTimeout = 20000
            readTimeout = 20000
        }
        val code = conn.responseCode
        if (code !in 200..299) {
            val err = BufferedReader(InputStreamReader(conn.errorStream, "UTF-8")).use { it.readText() }
            throw Exception("Delete failed ($code): $err")
        }
    }

    fun askPermanentLibrary(
        apiKey: String,
        storeName: String,
        conversationHistory: List<ChatTurn>
    ): String {
        val systemInstruction = """
            You are a thorough, scholarly personal library assistant.
            STRICT RULES:
            1. Answer ONLY using facts from the stored File Search library. Never use outside internet knowledge.
            2. Remember the full conversation history so the user can ask follow-up questions naturally without repeating context.
            3. Always structure EVERY answer into these exact 3 sections:

            ### 1. Overall Answer
            Give a clear, complete explanation answering the user's question based strictly on the retrieved book passages.

            ### 2. Exact Text From Source (As-Is)
            Copy the exact verbatim passage(s) from the source book word-for-word (in its original language and translation if present) without altering or summarizing the text.

            ### 3. Exact Reference Details
            List every identifying reference found in the text or metadata:
            - Book Title:
            - Chapter / Kitab / Section Name & Number:
            - Hadith / Serial / Entry / Verse Number (if applicable):
            - Page Number(s):

            4. If the topic does not exist in the stored library, reply: "This information was not found in your library."
        """.trimIndent()

        val contentsArray = JSONArray()
        // Keep last 12 turns (6 Q&A pairs) for strong memory without exceeding limits
        val recentHistory = conversationHistory.takeLast(12)
        for (turn in recentHistory) {
            contentsArray.put(JSONObject().apply {
                put("role", turn.role)
                put("parts", JSONArray().put(JSONObject().put("text", turn.text)))
            })
        }

        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent?key=$apiKey")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            doOutput = true
            connectTimeout = 30000
            readTimeout = 60000
        }

        val payload = JSONObject().apply {
            put("system_instruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", systemInstruction)))
            })
            put("contents", contentsArray)
            put("tools", JSONArray().put(JSONObject().apply {
                put("file_search", JSONObject().apply {
                    put("file_search_store_names", JSONArray().put(storeName))
                })
            }))
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.1)
            })
        }

        OutputStreamWriter(conn.outputStream, "UTF-8").use {
            it.write(payload.toString())
            it.flush()
        }

        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val responseText = BufferedReader(InputStreamReader(stream, "UTF-8")).use { it.readText() }
        if (code !in 200..299) return "API Error ($code): $responseText"

        val json = JSONObject(responseText)
        val candidate = json.getJSONArray("candidates").getJSONObject(0)
        val modelAnswer = candidate
            .getJSONObject("content")
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")

        // Extract exact PDF page numbers from Gemini's groundingMetadata
        val detectedPages = mutableSetOf<Int>()
        if (candidate.has("groundingMetadata")) {
            val gm = candidate.getJSONObject("groundingMetadata")
            if (gm.has("groundingChunks")) {
                val chunks = gm.getJSONArray("groundingChunks")
                for (i in 0 until chunks.length()) {
                    val chunk = chunks.getJSONObject(i)
                    if (chunk.has("pageNumber")) {
                        val p = chunk.optInt("pageNumber", -1)
                        if (p > 0) detectedPages.add(p)
                    }
                    if (chunk.has("retrievedContext")) {
                        val rc = chunk.getJSONObject("retrievedContext")
                        val p = rc.optInt("pageNumber", -1)
                        if (p > 0) detectedPages.add(p)
                    }
                }
            }
        }

        return if (detectedPages.isNotEmpty()) {
            "$modelAnswer\n\n[PDF Page Index Detected: ${detectedPages.sorted().joinToString(", ")}]"
        } else {
            modelAnswer
        }
    }
}
