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
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader

class MainActivity : AppCompatActivity() {

    private var db: BookDatabase? = null
    private lateinit var etApiKey: EditText
    private lateinit var tvStatus: TextView
    private lateinit var tvChatOutput: TextView
    private lateinit var etQuestion: EditText
    private lateinit var scrollChat: ScrollView

    private val pickBooksLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            indexSelectedBooks(uris)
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

        try {
            db = BookDatabase(this)
            updateStatus("Ready")
        } catch (e: Exception) {
            tvStatus.text = "DB Init Error"
            appendChat("\n[Database Startup Error: ${e.message}]\n")
        }

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                PDFBoxResourceLoader.init(applicationContext)
            } catch (_: Exception) {
            }
        }

        val prefs = getSharedPreferences("book_rag_prefs", Context.MODE_PRIVATE)
        etApiKey.setText(prefs.getString("gemini_api_key", ""))

        findViewById<Button>(R.id.btnSaveKey).setOnClickListener {
            val key = etApiKey.text.toString().trim()
            prefs.edit().putString("gemini_api_key", key).apply()
            Toast.makeText(this, "API Key Saved", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btnAddBooks).setOnClickListener {
            pickBooksLauncher.launch(arrayOf("application/pdf", "text/plain"))
        }

        findViewById<Button>(R.id.btnClearBooks).setOnClickListener {
            db?.clearAll()
            updateStatus("Database cleared")
            Toast.makeText(this, "All indexed books removed", Toast.LENGTH_SHORT).show()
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

    private fun indexSelectedBooks(uris: List<Uri>) {
        val database = db ?: return
        lifecycleScope.launch {
            updateStatus("Indexing ${uris.size} file(s)...")
            val indexedCount = withContext(Dispatchers.IO) {
                var count = 0
                for (uri in uris) {
                    val fileName = getFileName(uri)
                    try {
                        if (fileName.lowercase().endsWith(".pdf")) {
                            contentResolver.openInputStream(uri)?.use { inputStream ->
                                PDDocument.load(inputStream).use { document ->
                                    val stripper = PDFTextStripper()
                                    for (page in 1..document.numberOfPages) {
                                        stripper.startPage = page
                                        stripper.endPage = page
                                        val text = stripper.getText(document)
                                        database.insertBookPageChunks(fileName, page, text)
                                    }
                                }
                            }
                            count++
                        } else {
                            contentResolver.openInputStream(uri)?.use { inputStream ->
                                val text = BufferedReader(InputStreamReader(inputStream)).readText()
                                database.insertBookPageChunks(fileName, 1, text)
                            }
                            count++
                        }
                    } catch (e: Exception) {
                        withContext(Dispatchers.Main) {
                            appendChat("\n[Error reading $fileName: ${e.message}]\n")
                        }
                    }
                }
                count
            }
            updateStatus("Added $indexedCount book(s)")
            appendChat("\n[Indexed $indexedCount book(s) into local database]\n")
        }
    }

    private fun askQuestion(apiKey: String, question: String) {
        val database = db ?: return
        appendChat("\nYOU: $question\n")
        updateStatus("Searching books & asking Gemini...")

        lifecycleScope.launch {
            val answer = withContext(Dispatchers.IO) {
                try {
                    val matchingPassages = database.searchPassages(question, limit = 6)
                    GeminiClient.askGroundedQuestion(apiKey, question, matchingPassages)
                } catch (e: Exception) {
                    "Error: ${e.message}"
                }
            }
            appendChat("BOOK AI: $answer\n")
            updateStatus("Ready")
        }
    }

    private fun getFileName(uri: Uri): String {
        var name = "Unknown_Book"
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (cursor.moveToFirst() && nameIndex >= 0) {
                name = cursor.getString(nameIndex)
            }
        }
        return name
    }

    private fun updateStatus(message: String) {
        val count = db?.getIndexedBookCount() ?: 0
        tvStatus.text = "Indexed Books: $count | $message"
    }

    private fun appendChat(text: String) {
        tvChatOutput.append(text)
        scrollChat.post { scrollChat.fullScroll(ScrollView.FOCUS_DOWN) }
    }
}
