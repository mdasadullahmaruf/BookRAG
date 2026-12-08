package com.personal.bookrag

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private val activeDocs = mutableListOf<UploadedDoc>()
    private lateinit var etApiKey: EditText
    private lateinit var tvStatus: TextView
    private lateinit var tvChatOutput: TextView
    private lateinit var etQuestion: EditText
    private lateinit var scrollChat: ScrollView

    private val pickBooksLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            uploadSelectedFiles(uris)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etApiKey = findViewById(R.id.etApiKey)
        tvStatus = findViewById(R.id.tvStatus)
        tvChatOutput = findViewById(R.id.tvChatOutput)
        etQuestion = findViewById(R.id.etQuestion)
        scrollChat = findViewById(R.id.scrollChat)

        val prefs = getSharedPreferences("book_rag_prefs", Context.MODE_PRIVATE)
        etApiKey.setText(prefs.getString("gemini_api_key", ""))
        loadSavedDocs(prefs)
        updateStatus("Ready")

        findViewById<Button>(R.id.btnSaveKey).setOnClickListener {
            val key = etApiKey.text.toString().trim()
            prefs.edit().putString("gemini_api_key", key).apply()
            Toast.makeText(this, "API Key Saved", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btnAddBooks).setOnClickListener {
            val apiKey = prefs.getString("gemini_api_key", "") ?: ""
            if (apiKey.isEmpty()) {
                Toast.makeText(this, "Save your Google API Key first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            pickBooksLauncher.launch(arrayOf("*/*"))
        }

        findViewById<Button>(R.id.btnClearBooks).setOnClickListener {
            activeDocs.clear()
            saveDocs(prefs)
            updateStatus("Cleared attached files")
            Toast.makeText(this, "All files cleared", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btnAsk).setOnClickListener {
            val question = etQuestion.text.toString().trim()
            val apiKey = prefs.getString("gemini_api_key", "") ?: ""

            if (apiKey.isEmpty()) {
                Toast.makeText(this, "Please paste and save your Google API Key first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (question.isEmpty()) return@setOnClickListener

            etQuestion.setText("")
            askQuestion(apiKey, question)
        }
    }

    private fun uploadSelectedFiles(uris: List<Uri>) {
        val prefs = getSharedPreferences("book_rag_prefs", Context.MODE_PRIVATE)
        val apiKey = prefs.getString("gemini_api_key", "") ?: ""

        lifecycleScope.launch {
            updateStatus("Sending ${uris.size} file(s) to Gemini...")
            var added = 0
            for (uri in uris) {
                val fileName = getFileName(uri)
                val mimeType = detectMimeType(uri, fileName)
                try {
                    val uploaded = withContext(Dispatchers.IO) {
                        contentResolver.openInputStream(uri)?.use { stream ->
                            GeminiClient.uploadFileToGemini(apiKey, fileName, mimeType, stream)
                        } ?: throw Exception("Could not open file")
                    }
                    activeDocs.add(uploaded)
                    added++
                    appendChat("\n[Attached: $fileName]\n")
                } catch (e: Exception) {
                    appendChat("\n[Error attaching $fileName: ${e.message}]\n")
                }
            }
            saveDocs(prefs)
            updateStatus("Attached $added file(s)")
        }
    }

    private fun askQuestion(apiKey: String, question: String) {
        appendChat("\nYOU: $question\n")
        updateStatus("Gemini is reading & thinking...")

        lifecycleScope.launch {
            val answer = withContext(Dispatchers.IO) {
                try {
                    GeminiClient.askAboutUploadedDocs(apiKey, question, activeDocs.toList())
                } catch (e: Exception) {
                    "Error: ${e.message}"
                }
            }
            appendChat("BOOK AI: $answer\n")
            updateStatus("Ready")
        }
    }

    private fun detectMimeType(uri: Uri, fileName: String): String {
        val lower = fileName.lowercase()
        return when {
            lower.endsWith(".pdf") -> "application/pdf"
            lower.endsWith(".csv") -> "text/csv"
            lower.endsWith(".txt") || lower.endsWith(".md") -> "text/plain"
            else -> contentResolver.getType(uri) ?: "text/plain"
        }
    }

    private fun getFileName(uri: Uri): String {
        var name = "Document"
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (cursor.moveToFirst() && nameIndex >= 0) {
                name = cursor.getString(nameIndex)
            }
        }
        return name
    }

    private fun saveDocs(prefs: android.content.SharedPreferences) {
        val arr = JSONArray()
        for (doc in activeDocs) {
            arr.put(JSONObject().apply {
                put("name", doc.displayName)
                put("uri", doc.fileUri)
                put("mime", doc.mimeType)
            })
        }
        prefs.edit().putString("saved_docs_json", arr.toString()).apply()
    }

    private fun loadSavedDocs(prefs: android.content.SharedPreferences) {
        activeDocs.clear()
        val raw = prefs.getString("saved_docs_json", "[]") ?: "[]"
        val arr = JSONArray(raw)
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            activeDocs.add(
                UploadedDoc(
                    displayName = obj.getString("name"),
                    fileUri = obj.getString("uri"),
                    mimeType = obj.getString("mime")
                )
            )
        }
    }

    private fun updateStatus(message: String) {
        tvStatus.text = "Attached Files: ${activeDocs.size} | $message"
    }

    private fun appendChat(text: String) {
        tvChatOutput.append(text)
        scrollChat.post { scrollChat.fullScroll(ScrollView.FOCUS_DOWN) }
    }
}
