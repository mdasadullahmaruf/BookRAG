package com.personal.bookrag

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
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
import androidx.documentfile.provider.DocumentFile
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
    private var activeFolderStatus: TextView? = null
    private var activeBooksListView: ListView? = null
    private var storedBooksList = mutableListOf<PermanentBook>()
    private var isSyncing = false

    private val pickBooksLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            uploadBooksToPermanentStore(uris)
        }
    }

    private val linkFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri: Uri? ->
        if (treeUri != null) {
            val takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION
            try {
                contentResolver.takePersistableUriPermission(treeUri, takeFlags)
            } catch (_: Exception) {
            }
            val prefs = getSharedPreferences("book_rag_prefs", Context.MODE_PRIVATE)
            prefs.edit().putString("linked_folder_uri", treeUri.toString()).apply()
            activeFolderStatus?.text = "Linked Folder Active! Auto-syncing new files..."
            Toast.makeText(this, "Folder linked! Syncing files now...", Toast.LENGTH_SHORT).show()
            syncLinkedFolderAutomatically()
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

    override fun onResume() {
        super.onResume()
        // Automatically detect and upload any new files pasted into your linked phone folder
        syncLinkedFolderAutomatically()
    }

    private fun syncLinkedFolderAutomatically() {
        if (isSyncing) return
        val prefs = getSharedPreferences("book_rag_prefs", Context.MODE_PRIVATE)
        val apiKey = prefs.getString("gemini_api_key", "") ?: ""
        val folderUriStr = prefs.getString("linked_folder_uri", null) ?: return
        if (apiKey.isEmpty()) return

        val folderUri = Uri.parse(folderUriStr)
        val rootDir = DocumentFile.fromTreeUri(this, folderUri) ?: return
        if (!rootDir.exists() || !rootDir.canRead()) return

        val syncedSet = prefs.getStringSet("synced_file_keys", emptySet())?.toMutableSet() ?: mutableSetOf()

        isSyncing = true
        lifecycleScope.launch {
            try {
                val allFiles = withContext(Dispatchers.IO) {
                    collectSupportedFiles(rootDir)
                }

                val newFiles = allFiles.filter { doc ->
                    val uniqueKey = "${doc.name}_${doc.length()}"
                    !syncedSet.contains(uniqueKey)
                }

                if (newFiles.isEmpty()) {
                    isSyncing = false
                    return@launch
                }

                tvSubtitle.text = "Auto-syncing ${newFiles.size} new book(s) from folder..."
                activeSettingsStatus?.text = "Auto-syncing ${newFiles.size} new book(s)..."

                var uploadedCount = 0
                val storeName = withContext(Dispatchers.IO) {
                    val s = GeminiClient.getOrCreatePermanentStore(
                        apiKey,
                        prefs.getString("permanent_store_name", null)
                    )
                    prefs.edit().putString("permanent_store_name", s).apply()
                    s
                }

                for (doc in newFiles) {
                    val fileName = doc.name ?: "Book.pdf"
                    val mimeType = detectMimeType(doc.uri, fileName)
                    val uniqueKey = "${fileName}_${doc.length()}"
                    try {
                        withContext(Dispatchers.IO) {
                            contentResolver.openInputStream(doc.uri)?.use { stream ->
                                GeminiClient.uploadToPermanentStore(
                                    apiKey, storeName, fileName, mimeType, stream
                                )
                            } ?: throw Exception("Cannot read $fileName")
                        }
                        syncedSet.add(uniqueKey)
                        prefs.edit().putStringSet("synced_file_keys", syncedSet).apply()
                        uploadedCount++
                        tvSubtitle.text = "Auto-synced $uploadedCount/${newFiles.size}: $fileName"
                    } catch (e: Exception) {
                        appendChat("\n[Auto-Sync Error ($fileName): ${e.message}]\n")
                    }
                }

                if (uploadedCount > 0) {
                    Toast.makeText(
                        this@MainActivity,
                        "Auto-added $uploadedCount new book(s) to permanent library!",
                        Toast.LENGTH_LONG
                    ).show()
                    loadStoredBooksIntoList()
                }
            } finally {
                isSyncing = false
                refreshSubtitle()
            }
        }
    }

    private fun collectSupportedFiles(dir: DocumentFile): List<DocumentFile> {
        val result = mutableListOf<DocumentFile>()
        for (file in dir.listFiles()) {
            if (file.isDirectory) {
                result.addAll(collectSupportedFiles(file))
            } else if (file.isFile) {
                val lower = (file.name ?: "").lowercase()
                if (lower.endsWith(".pdf") || lower.endsWith(".txt") || lower.endsWith(".csv") || lower.endsWith(".md")) {
                    result.add(file)
                }
            }
        }
        return result
    }

    private fun openSettingsDialog() {
        val prefs = getSharedPreferences("book_rag_prefs", Context.MODE_PRIVATE)
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_settings, null)

        val etKey = view.findViewById<EditText>(R.id.etSettingsApiKey)
        val btnSave = view.findViewById<Button>(R.id.btnSettingsSaveKey)
        val btnLinkFolder = view.findViewById<Button>(R.id.btnLinkSyncFolder)
        val tvFolder = view.findViewById<TextView>(R.id.tvLinkedFolderStatus)
        val btnUpload = view.findViewById<Button>(R.id.btnSettingsUploadBook)
        val tvStatus = view.findViewById<TextView>(R.id.tvSettingsUploadStatus)
        val lvBooks = view.findViewById<ListView>(R.id.lvStoredBooks)

        activeSettingsStatus = tvStatus
        activeFolderStatus = tvFolder
        activeBooksListView = lvBooks
        etKey.setText(prefs.getString("gemini_api_key", ""))

        val existingFolder = prefs.getString("linked_folder_uri", null)
        if (!existingFolder.isNullOrEmpty()) {
            tvFolder.text = "Folder Linked! Any file you paste there auto-syncs."
        }

        btnSave.setOnClickListener {
            val key = etKey.text.toString().trim()
            prefs.edit().putString("gemini_api_key", key).apply()
            Toast.makeText(this, "API Key Saved", Toast.LENGTH_SHORT).show()
            loadStoredBooksIntoList()
            syncLinkedFolderAutomatically()
        }

        btnLinkFolder.setOnClickListener {
            val key = prefs.getString("gemini_api_key", "") ?: ""
            if (key.isEmpty()) {
                Toast.makeText(this, "Save your API Key first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            linkFolderLauncher.launch(null)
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
                activeFolderStatus = null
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
