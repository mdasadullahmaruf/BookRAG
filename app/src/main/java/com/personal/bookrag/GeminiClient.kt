package com.personal.bookrag

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

object GeminiClient {

    fun askGroundedQuestion(
        apiKey: String,
        question: String,
        passages: List<BookPassage>
    ): String {
        if (passages.isEmpty()) {
            return "No matching passages were found in your indexed books for this question."
        }

        val contextBuilder = StringBuilder()
        passages.forEachIndexed { index, passage ->
            contextBuilder.append("--- EXCERPT ${index + 1} [Book: ${passage.bookTitle} | Page: ${passage.pageNumber}] ---\n")
            contextBuilder.append(passage.content).append("\n\n")
        }

        val systemInstruction = """
            You are a strict personal library assistant.
            RULES:
            1. Answer the user's question ONLY using the provided book excerpts below.
            2. Do NOT use outside internet knowledge or make assumptions beyond the text.
            3. Always cite the exact Book Title and Page Number for every fact you state.
            4. If the provided excerpts do not contain the answer, reply exactly: "This information was not found in your uploaded books."
        """.trimIndent()

        val userPrompt = """
            BOOK EXCERPTS:
            $contextBuilder

            USER QUESTION:
            $question
        """.trimIndent()

        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent?key=$apiKey")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            doOutput = true
            connectTimeout = 20000
            readTimeout = 30000
        }

        val payload = JSONObject().apply {
            put("system_instruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", systemInstruction)))
            })
            put("contents", JSONArray().put(JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", userPrompt)))
            }))
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.1)
            })
        }

        OutputStreamWriter(conn.outputStream, "UTF-8").use { writer ->
            writer.write(payload.toString())
            writer.flush()
        }

        val responseCode = conn.responseCode
        val stream = if (responseCode in 200..299) conn.inputStream else conn.errorStream
        val responseText = BufferedReader(InputStreamReader(stream, "UTF-8")).use { it.readText() }

        if (responseCode !in 200..299) {
            return "API Error ($responseCode): $responseText"
        }

        val jsonResponse = JSONObject(responseText)
        return jsonResponse
            .getJSONArray("candidates")
            .getJSONObject(0)
            .getJSONObject("content")
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")
    }
}
