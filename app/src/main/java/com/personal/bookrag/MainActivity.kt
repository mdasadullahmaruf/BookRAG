package com.personal.bookrag

import android.app.AlertDialog
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var tvSubtitle: TextView
    private lateinit var tvChatOutput: TextView
    private lateinit var etQuestion: EditText
    private lateinit var scrollChat: ScrollView

    private val conversationHistory = mutableListOf<ChatTurn>()
    private var activeSettingsStatus: TextView? = null
    private var activeBooksListView: ListView? = null
    private var storedBooksList = mutableListOf<PermanentBook>()

    private val pickBooksLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            uploadBooksToPermanentStore(uris)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvSubtitle = findViewById(R.id.tvSubtitle)
        tvChatOutput = findViewById(R.id.tvChatOutput)
        etQuestion = findViewById(R.id.etQuestion)
        scrollChat = findViewById(R.id.scrollChat)

        refreshSubtitle()

        findViewById<Button>(R.id.btnNewChat).setOnClickListener {
            conversationHistory.clear()
            tvChatOutput.text = "Started a new conversation. Ask anything about your permanent book library.\n"
            Toast.makeText(this, "Conversation memory cleared", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btnOpenSettings).setOnClickListener {
            openSettingsDialog()
        }

        findViewById<Button>(R.id.btnAsk).setOnClickListener {
            val prefs = getSharedPreferences("book_rag_prefs", Context.MODE_PRIVATE)
            val apiKey = prefs.getString("gemini_api_key", "") ?: ""
            val question = etQuestion.text.toString().trim()

            if (apiKey.isEmpty()) {
                Toast.makeText(this, "Open ⚙ Library to save your API Key first", Toast.LENGTH_SHORT).show()
                openSettingsDialog()
                return@setOnClickListener
            }
            if (question.isEmpty()) return@setOnClickListener

            etQuestion.setText("")
            askQuestion(apiKey, question)
        }
    }

    private fun openSettingsDialog() {
        val prefs = getSharedPreferences("book_rag_prefs", Context.MODE_PRIVATE)
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_settings, null)

        val etKey = view.findViewById<EditText>(R.id.etSettingsApiKey)
        val btnSave = view.findViewById<Button>(R.id.btnSettingsSaveKey)
        val btnUpload = view.findViewById<Button>(R.id.btnSettingsUploadBook)
        val tvStatus = view.findViewById<TextView>(R.id.tvSettingsUploadStatus)
        val lvBooks = view.findViewById<ListView>(R.id.lvStoredBooks)

        activeSettingsStatus = tvStatus
        activeBooksListView = lvBooks
        etKey.setText(prefs.getString("gemini_api_key", ""))

        btnSave.setOnClickListener {
            val key = etKey.text.toString().trim()
            prefs.edit().putString("gemini_api_key", key).apply()
            Toast.makeText(this, "API Key Saved", Toast.LENGTH_SHORT).show()
            loadStoredBooksIntoList()
        }

        btnUpload.setOnClickListener {
            val key = prefs.getString("gemini_api_key", "") ?: ""
            if (key.isEmpty()) {
                Toast.makeText(this, "Save your API Key first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            pickBooksLauncher.launch(arrayOf("*/*"))
        }

        lvBooks.setOnItemClickListener { _, _, position, _ ->
            if (position in storedBooksList.indices) {
                val book = storedBooksList[position]
                AlertDialog.Builder(this)
                    .setTitle("Delete Permanent Book?")
                    .setMessage("Remove '${book.displayName}' from your permanent storage?")
                    .setPositiveButton("Delete") { _, _ ->
                        deleteBook(book)
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }

        AlertDialog.Builder(this)
            .setView(view)
            .setPositiveButton("Done") { _, _ ->
                activeSettingsStatus = null
                activeBooksListView = null
                refreshSubtitle()
            }
            .show()

        loadStoredBooksIntoList()
    }

    private fun loadStoredBooksIntoList() {
        val prefs = getSharedPreferences("book_rag_prefs", Context.MODE_PRIVATE)
        val apiKey = prefs.getString("gemini_api_key", "") ?: ""
        if (apiKey.isEmpty()) return

        activeSettingsStatus?.text = "Loading permanent library..."
        lifecycleScope.launch {
            try {
                val books = withContext(Dispatchers.IO) {
                    val storeName = GeminiClient.getOrCreatePermanentStore(
                        apiKey,
                        prefs.getString("permanent_store_name", null)
                    )
                    prefs.edit().putString("permanent_store_name", storeName).apply()
                    GeminiClient.listStoredBooks(apiKey, storeName)
                }
                storedBooksList = books.toMutableList()
                val titles = books.map { "📘 ${it.displayName}  (Tap to delete)" }
                activeBooksListView?.adapter = ArrayAdapter(
                    this@MainActivity,
                    android.R.layout.simple_list_item_1,
                    titles
                )
                activeSettingsStatus?.text = "Permanent Books Stored: ${books.size}"
                refreshSubtitle()
            } catch (e: Exception) {
                activeSettingsStatus?.text = "Error: ${e.message}"
            }
        }
    }

    private fun uploadBooksToPermanentStore(uris: List<Uri>) {
        val prefs = getSharedPreferences("book_rag_prefs", Context.MODE_PRIVATE)
        val apiKey = prefs.getString("gemini_api_key", "") ?: ""

        lifecycleScope.launch {
            activeSettingsStatus?.text = "Uploading ${uris.size} file(s) to permanent storage..."
            var successCount = 0
            for (uri in uris) {
                val fileName = getFileName(uri)
                val mimeType = detectMimeType(uri, fileName)
                try {
                    withContext(Dispatchers.IO) {
                        val storeName = GeminiClient.getOrCreatePermanentStore(
                            apiKey,
                            prefs.getString("permanent_store_name", null)
                        )
                        prefs.edit().putString("permanent_store_name", storeName).apply()
                        contentResolver.openInputStream(uri)?.use { stream ->
                            GeminiClient.uploadToPermanentStore(
                                apiKey, storeName, fileName, mimeType, stream
                            )
                        } ?: throw Exception("Cannot open file")
                    }
                    successCount++
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "Failed ($fileName): ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
            activeSettingsStatus?.text = "Uploaded $successCount file(s) permanently."
            loadStoredBooksIntoList()
        }
    }

    private fun deleteBook(book: PermanentBook) {
        val prefs = getSharedPreferences("book_rag_prefs", Context.MODE_PRIVATE)
        val apiKey = prefs.getString("gemini_api_key", "") ?: ""

        lifecycleScope.launch {
            activeSettingsStatus?.text = "Deleting ${book.displayName}..."
            try {
                withContext(Dispatchers.IO) {
                    GeminiClient.deleteStoredBook(apiKey, book.resourceName)
                }
                Toast.makeText(this@MainActivity, "Deleted ${book.displayName}", Toast.LENGTH_SHORT).show()
                loadStoredBooksIntoList()
            } catch (e: Exception) {
                activeSettingsStatus?.text = "Delete Error: ${e.message}"
            }
        }
    }

    private fun askQuestion(apiKey: String, question: String) {
        val prefs = getSharedPreferences("book_rag_prefs", Context.MODE_PRIVATE)
        appendChat("\nYOU: $question\n")
        tvSubtitle.text = "Searching permanent library..."

        conversationHistory.add(ChatTurn(role = "user", text = question))

        lifecycleScope.launch {
            val answer = withContext(Dispatchers.IO) {
                try {
                    val storeName = GeminiClient.getOrCreatePermanentStore(
                        apiKey,
                        prefs.getString("permanent_store_name", null)
                    )
                    prefs.edit().putString("permanent_store_name", storeName).apply()
                    GeminiClient.askPermanentLibrary(apiKey, storeName, conversationHistory.toList())
                } catch (e: Exception) {
                    "Error: ${e.message}"
                }
            }

            if (!answer.startsWith("API Error") && !answer.startsWith("Error:")) {
                conversationHistory.add(ChatTurn(role = "model", text = answer))
            }

            appendChat("\nBOOK AI:\n$answer\n----------------------------------------\n")
            refreshSubtitle()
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

    private fun refreshSubtitle() {
        val prefs = getSharedPreferences("book_rag_prefs", Context.MODE_PRIVATE)
        val hasKey = !prefs.getString("gemini_api_key", "").isNullOrEmpty()
        tvSubtitle.text = if (hasKey) "Permanent Library Ready" else "Tap ⚙ Library to set API Key"
    }

    private fun appendChat(text: String) {
        tvChatOutput.append(text)
        scrollChat.post { scrollChat.fullScroll(ScrollView.FOCUS_DOWN) }
    }
}
