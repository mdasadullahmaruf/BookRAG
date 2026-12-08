package com.personal.bookrag

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

data class UploadedDoc(
    val displayName: String,
    val fileUri: String,
    val mimeType: String
)

object GeminiClient {

    fun uploadFileToGemini(
        apiKey: String,
        displayName: String,
        mimeType: String,
        inputStream: InputStream
    ): UploadedDoc {
        val fileBytes = inputStream.readBytes()
        val url = URL("https://generativelanguage.googleapis.com/upload/v1beta/files?uploadType=media&key=$apiKey")

        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            setRequestProperty("Content-Type", mimeType)
            setRequestProperty("X-Goog-Upload-Protocol", "raw")
            doOutput = true
            connectTimeout = 30000
            readTimeout = 60000
        }

        conn.outputStream.use { out ->
            out.write(fileBytes)
            out.flush()
        }

        val responseCode = conn.responseCode
        val stream = if (responseCode in 200..299) conn.inputStream else conn.errorStream
        val responseText = BufferedReader(InputStreamReader(stream, "UTF-8")).use { it.readText() }

        if (responseCode !in 200..299) {
            throw Exception("Upload failed ($responseCode): $responseText")
        }

        val fileObj = JSONObject(responseText).getJSONObject("file")
        val fileUri = fileObj.getString("uri")
        return UploadedDoc(displayName = displayName, fileUri = fileUri, mimeType = mimeType)
    }

    fun askAboutUploadedDocs(
        apiKey: String,
        question: String,
        docs: List<UploadedDoc>
    ): String {
        if (docs.isEmpty()) {
            return "Please add at least one PDF, TXT, or CSV file first."
        }

        val systemInstruction = """
            You are a smart personal assistant that reads and understands the user's attached files/books/datasheets completely.
            RULES:
            1. Answer the user's question naturally and intelligently by understanding the full meaning of the attached files.
            2. Base your answer strictly on the attached files. Do NOT bring in outside internet facts.
            3. Cite the file name, section, row, or page number where you found the information.
            4. Only say "This is not in your attached files" if the concept genuinely does not exist anywhere in the documents.
        """.trimIndent()

        val userParts = JSONArray()
        for (doc in docs) {
            userParts.put(JSONObject().apply {
                put("file_data", JSONObject().apply {
                    put("mime_type", doc.mimeType)
                    put("file_uri", doc.fileUri)
                })
            })
        }
        userParts.put(JSONObject().put("text", question))

        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=$apiKey")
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
            put("contents", JSONArray().put(JSONObject().apply {
                put("parts", userParts)
            }))
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.2)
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
