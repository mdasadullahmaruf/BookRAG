package com.personal.bookrag

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var tvSubtitle: TextView
    private lateinit var tvChatOutput: TextView
    private lateinit var etQuestion: EditText
    private lateinit var scrollChat: ScrollView

    private val conversationHistory = mutableListOf<ChatTurn>()
    private var activeSourceCountHeader: TextView? = null
    private var activeSettingsStatus: TextView? = null
    private var activeFolderStatus: TextView? = null
    private var activeSourcesListView: ListView? = null
    private var storedSourcesList = mutableListOf<PermanentBook>()

    private var isSyncing = false
    private var folderObserver: ContentObserver? = null
    private var debounceSyncJob: Job? = null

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
            activeFolderStatus?.text = "Auto-Sync Folder Linked! Watching for new files..."
            registerFolderWatcher()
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
        registerFolderWatcher()

        findViewById<Button>(R.id.btnNewChat).setOnClickListener {
            conversationHistory.clear()
            tvChatOutput.text = "Started a new conversation. Ask anything about your sources.\n"
            Toast.makeText(this, "Conversation memory cleared", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btnOpenSettings).setOnClickListener {
            openSourcesDialog()
        }

        findViewById<Button>(R.id.btnAsk).setOnClickListener {
            val prefs = getSharedPreferences("book_rag_prefs", Context.MODE_PRIVATE)
            val apiKey = prefs.getString("gemini_api_key", "") ?: ""
            val question = etQuestion.text.toString().trim()

            if (apiKey.isEmpty()) {
                Toast.makeText(this, "Open ⚙ Sources to save your API Key first", Toast.LENGTH_SHORT).show()
                openSourcesDialog()
                return@setOnClickListener
            }
            if (question.isEmpty()) return@setOnClickListener

            etQuestion.setText("")
            askQuestion(apiKey, question)
        }
    }

    override fun onResume() {
        super.onResume()
        registerFolderWatcher()
        syncLinkedFolderAutomatically()
    }

    override fun onDestroy() {
        super.onDestroy()
        folderObserver?.let { contentResolver.unregisterContentObserver(it) }
    }

    private fun registerFolderWatcher() {
        val prefs = getSharedPreferences("book_rag_prefs", Context.MODE_PRIVATE)
        val folderUriStr = prefs.getString("linked_folder_uri", null) ?: return
        val treeUri = Uri.parse(folderUriStr)

        folderObserver?.let { contentResolver.unregisterContentObserver(it) }

        val childrenUri = try {
            DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri,
                DocumentsContract.getTreeDocumentId(treeUri)
            )
        } catch (_: Exception) {
            treeUri
        }

        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                super.onChange(selfChange)
                // Wait 1.5 seconds after file paste completes so large PDFs finish copying
                debounceSyncJob?.cancel()
                debounceSyncJob = lifecycleScope.launch {
                    delay(1500)
                    syncLinkedFolderAutomatically()
                }
            }
        }

        try {
            contentResolver.registerContentObserver(childrenUri, true, observer)
            folderObserver = observer
        } catch (_: Exception) {
        }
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
                    doc.length() > 0 && !syncedSet.contains(uniqueKey)
                }

                if (newFiles.isEmpty()) {
                    isSyncing = false
                    return@launch
                }

                tvSubtitle.text = "Syncing ${newFiles.size} new source(s)..."
                activeSettingsStatus?.text = "Syncing ${newFiles.size} new source(s)..."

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
                    val fileName = doc.name ?: "Source.pdf"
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
                        tvSubtitle.text = "Synced $uploadedCount/${newFiles.size}: $fileName"
                    } catch (e: Exception) {
                        activeSettingsStatus?.text = "Sync failed ($fileName) - will retry automatically"
                    }
                }

                if (uploadedCount > 0) {
                    Toast.makeText(
                        this@MainActivity,
                        "Auto-synced $uploadedCount new source(s)!",
                        Toast.LENGTH_SHORT
                    ).show()
                    loadStoredSourcesIntoList()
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

    private fun openSourcesDialog() {
        val prefs = getSharedPreferences("book_rag_prefs", Context.MODE_PRIVATE)
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_settings, null)

        val etKey = view.findViewById<EditText>(R.id.etSettingsApiKey)
        val btnSave = view.findViewById<Button>(R.id.btnSettingsSaveKey)
        val btnLinkFolder = view.findViewById<Button>(R.id.btnLinkSyncFolder)
        val tvFolder = view.findViewById<TextView>(R.id.tvLinkedFolderStatus)
        val tvCountHeader = view.findViewById<TextView>(R.id.tvSourceCountHeader)
        val btnSyncNow = view.findViewById<Button>(R.id.btnSyncNow)
        val tvStatus = view.findViewById<TextView>(R.id.tvSettingsUploadStatus)
        val lvSources = view.findViewById<ListView>(R.id.lvStoredBooks)

        activeSourceCountHeader = tvCountHeader
        activeSettingsStatus = tvStatus
        activeFolderStatus = tvFolder
        activeSourcesListView = lvSources
        etKey.setText(prefs.getString("gemini_api_key", ""))

        val existingFolder = prefs.getString("linked_folder_uri", null)
        if (!existingFolder.isNullOrEmpty()) {
            tvFolder.text = "Auto-Sync Active: Paste files in your linked folder anytime."
        }

        btnSave.setOnClickListener {
            val key = etKey.text.toString().trim()
            prefs.edit().putString("gemini_api_key", key).apply()
            Toast.makeText(this, "API Key Saved", Toast.LENGTH_SHORT).show()
            loadStoredSourcesIntoList()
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

        btnSyncNow.setOnClickListener {
            syncLinkedFolderAutomatically()
            loadStoredSourcesIntoList()
        }

        lvSources.setOnItemClickListener { _, _, position, _ ->
            if (position in storedSourcesList.indices) {
                val source = storedSourcesList[position]
                AlertDialog.Builder(this)
                    .setTitle("Delete Source?")
                    .setMessage("Remove '${source.displayName}' from your sources?")
                    .setPositiveButton("Delete") { _, _ ->
                        deleteSource(source)
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }

        AlertDialog.Builder(this)
            .setView(view)
            .setPositiveButton("Done") { _, _ ->
                activeSourceCountHeader = null
                activeSettingsStatus = null
                activeFolderStatus = null
                activeSourcesListView = null
                refreshSubtitle()
            }
            .show()

        loadStoredSourcesIntoList()
    }

    private fun loadStoredSourcesIntoList() {
        val prefs = getSharedPreferences("book_rag_prefs", Context.MODE_PRIVATE)
        val apiKey = prefs.getString("gemini_api_key", "") ?: ""
        if (apiKey.isEmpty()) return

        activeSettingsStatus?.text = "Loading sources..."
        lifecycleScope.launch {
            try {
                val sources = withContext(Dispatchers.IO) {
                    val storeName = GeminiClient.getOrCreatePermanentStore(
                        apiKey,
                        prefs.getString("permanent_store_name", null)
                    )
                    prefs.edit().putString("permanent_store_name", storeName).apply()
                    GeminiClient.listStoredBooks(apiKey, storeName)
                }
                storedSourcesList = sources.toMutableList()
                activeSourceCountHeader?.text = "Total Sources: ${sources.size}"
                activeSettingsStatus?.text = if (sources.isEmpty()) {
                    "No sources synced yet. Paste files into your linked folder."
                } else {
                    "Tap any source below to delete it."
                }
                activeSourcesListView?.adapter = SourceListAdapter(sources)
                refreshSubtitle()
            } catch (e: Exception) {
                activeSettingsStatus?.text = "Error loading sources: ${e.message}"
            }
        }
    }

    private inner class SourceListAdapter(private val items: List<PermanentBook>) : BaseAdapter() {
        override fun getCount(): Int = items.size
        override fun getItem(position: Int): Any = items[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val row = convertView ?: LayoutInflater.from(this@MainActivity)
                .inflate(R.layout.item_source, parent, false)
            val tvIndex = row.findViewById<TextView>(R.id.tvSourceIndex)
            val tvName = row.findViewById<TextView>(R.id.tvSourceName)

            tvIndex.text = "${position + 1}."
            tvName.text = items[position].displayName
            return row
        }
    }

    private fun deleteSource(source: PermanentBook) {
        val prefs = getSharedPreferences("book_rag_prefs", Context.MODE_PRIVATE)
        val apiKey = prefs.getString("gemini_api_key", "") ?: ""

        lifecycleScope.launch {
            activeSettingsStatus?.text = "Deleting ${source.displayName}..."
            try {
                withContext(Dispatchers.IO) {
                    GeminiClient.deleteStoredBook(apiKey, source.resourceName)
                }
                // Also remove from synced_file_keys so it can be re-synced later if needed
                val syncedSet = prefs.getStringSet("synced_file_keys", emptySet())?.toMutableSet() ?: mutableSetOf()
                syncedSet.removeAll { it.startsWith("${source.displayName}_") }
                prefs.edit().putStringSet("synced_file_keys", syncedSet).apply()

                Toast.makeText(this@MainActivity, "Deleted ${source.displayName}", Toast.LENGTH_SHORT).show()
                loadStoredSourcesIntoList()
            } catch (e: Exception) {
                activeSettingsStatus?.text = "Delete Error: ${e.message}"
            }
        }
    }

    private fun askQuestion(apiKey: String, question: String) {
        val prefs = getSharedPreferences("book_rag_prefs", Context.MODE_PRIVATE)
        appendChat("\nYOU: $question\n")
        tvSubtitle.text = "Searching sources..."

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

    private fun refreshSubtitle() {
        val prefs = getSharedPreferences("book_rag_prefs", Context.MODE_PRIVATE)
        val hasKey = !prefs.getString("gemini_api_key", "").isNullOrEmpty()
        tvSubtitle.text = if (hasKey) "Sources Ready" else "Tap ⚙ Sources to set API Key"
    }

    private fun appendChat(text: String) {
        tvChatOutput.append(text)
        scrollChat.post { scrollChat.fullScroll(ScrollView.FOCUS_DOWN) }
    }
}
