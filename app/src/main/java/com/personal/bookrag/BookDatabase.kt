package com.personal.bookrag

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class BookPassage(
    val bookTitle: String,
    val pageNumber: Int,
    val content: String
)

class BookDatabase(context: Context) : SQLiteOpenHelper(context, "personal_books_v2.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE passages (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                book_title TEXT,
                page_number INTEGER,
                content TEXT
            );
        """.trimIndent())

        db.execSQL("""
            CREATE TABLE books (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT UNIQUE
            );
        """.trimIndent())
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS passages")
        db.execSQL("DROP TABLE IF EXISTS books")
        onCreate(db)
    }

    fun insertBookPageChunks(bookTitle: String, pageNumber: Int, pageText: String) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("title", bookTitle)
        }
        db.insertWithOnConflict("books", null, values, SQLiteDatabase.CONFLICT_IGNORE)

        val cleanText = pageText.replace(Regex("\\s+"), " ").trim()
        if (cleanText.length < 30) return

        val chunkSize = 1200
        val overlap = 200
        var start = 0

        db.beginTransaction()
        try {
            while (start < cleanText.length) {
                val end = minOf(start + chunkSize, cleanText.length)
                val chunk = cleanText.substring(start, end)
                val row = ContentValues().apply {
                    put("book_title", bookTitle)
                    put("page_number", pageNumber)
                    put("content", chunk)
                }
                db.insert("passages", null, row)
                if (end == cleanText.length) break
                start += (chunkSize - overlap)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun searchPassages(userQuery: String, limit: Int = 6): List<BookPassage> {
        val keywords = userQuery.lowercase()
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .split(Regex("\\s+"))
            .filter { it.length >= 3 }
            .distinct()

        if (keywords.isEmpty()) return emptyList()

        val db = readableDatabase
        val whereClauses = keywords.joinToString(" OR ") { "LOWER(content) LIKE ?" }
        val whereArgs = keywords.map { "%$it%" }.toTypedArray()

        val candidates = mutableListOf<Pair<Int, BookPassage>>()
        val cursor = db.rawQuery(
            "SELECT book_title, page_number, content FROM passages WHERE $whereClauses LIMIT 200",
            whereArgs
        )

        cursor.use {
            while (it.moveToNext()) {
                val title = it.getString(0)
                val page = it.getInt(1)
                val text = it.getString(2)
                val lowerText = text.lowercase()
                val score = keywords.count { kw -> lowerText.contains(kw) }
                candidates.add(score to BookPassage(title, page, text))
            }
        }

        return candidates
            .sortedByDescending { it.first }
            .take(limit)
            .map { it.second }
    }

    fun getIndexedBookCount(): Int {
        val cursor = readableDatabase.rawQuery("SELECT COUNT(*) FROM books", null)
        cursor.use {
            return if (it.moveToFirst()) it.getInt(0) else 0
        }
    }

    fun clearAll() {
        val db = writableDatabase
        db.execSQL("DELETE FROM passages")
        db.execSQL("DELETE FROM books")
    }
}
