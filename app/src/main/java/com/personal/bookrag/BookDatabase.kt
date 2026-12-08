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

class BookDatabase(context: Context) : SQLiteOpenHelper(context, "personal_books.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE VIRTUAL TABLE passages USING fts5(
                book_title,
                page_number UNINDEXED,
                content,
                tokenize='porter unicode61'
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

        // Split long pages into ~1200-character overlapping chunks for high retrieval accuracy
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
        val results = mutableListOf<BookPassage>()
        // Extract meaningful keywords (3+ chars) for FTS5 OR matching ranked by BM25
        val keywords = userQuery.lowercase()
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .split(Regex("\\s+"))
            .filter { it.length >= 3 }
            .distinct()

        if (keywords.isEmpty()) return results

        val ftsQuery = keywords.joinToString(" OR ") { "\"$it\"" }
        val db = readableDatabase

        val cursor = db.rawQuery(
            """
            SELECT book_title, page_number, content
            FROM passages
            WHERE passages MATCH ?
            ORDER BY bm25(passages)
            LIMIT ?
            """.trimIndent(),
            arrayOf(ftsQuery, limit.toString())
        )

        cursor.use {
            while (it.moveToNext()) {
                results.add(
                    BookPassage(
                        bookTitle = it.getString(0),
                        pageNumber = it.getInt(1),
                        content = it.getString(2)
                    )
                )
            }
        }
        return results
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
