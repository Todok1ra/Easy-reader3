package com.easyreader.app.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.easyreader.app.parser.Block
import com.easyreader.app.parser.BookParser
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

class BookLibrary(private val context: Context) {
    private val booksDir = File(context.filesDir, "books").apply { mkdirs() }
    private val metaFile = File(context.filesDir, "library.json")

    fun fileOf(book: Book): File = File(booksDir, book.fileName)

    fun loadBlocks(book: Book): List<Block> = BookParser.parse(fileOf(book), book.format)

    @Synchronized
    fun loadBooks(): List<Book> {
        if (!metaFile.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(metaFile.readText(Charsets.UTF_8))
            val list = ArrayList<Book>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val fileName = obj.getString("fileName")
                if (!File(booksDir, fileName).exists()) continue
                val format = runCatching { BookFormat.valueOf(obj.getString("format")) }
                    .getOrDefault(BookFormat.fromFilename(fileName))
                list += Book(
                    id = obj.getString("id"),
                    title = obj.getString("title"),
                    author = obj.optString("author", ""),
                    fileName = fileName,
                    format = format,
                    position = obj.optInt("position", 0),
                    total = obj.optInt("total", 0),
                    lastOpenedAt = obj.optLong("lastOpenedAt", 0L),
                )
            }
            list.sortedByDescending { it.lastOpenedAt }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun saveBooks(books: List<Book>) {
        val arr = JSONArray()
        for (b in books) {
            arr.put(
                JSONObject().apply {
                    put("id", b.id)
                    put("title", b.title)
                    put("author", b.author)
                    put("fileName", b.fileName)
                    put("format", b.format.name)
                    put("position", b.position)
                    put("total", b.total)
                    put("lastOpenedAt", b.lastOpenedAt)
                },
            )
        }
        metaFile.writeText(arr.toString(), Charsets.UTF_8)
    }

    fun importFromUri(uri: Uri): Book {
        val originalName = queryDisplayName(uri) ?: "Книга.txt"
        val format = BookFormat.fromFilename(originalName)
        val ext = if (originalName.lowercase().endsWith(".fb2.zip")) "fb2.zip" else format.ext
        val id = UUID.randomUUID().toString()
        val storedName = "$id.$ext"
        val dest = File(booksDir, storedName)

        context.contentResolver.openInputStream(uri)?.use { input ->
            dest.outputStream().use { output -> input.copyTo(output) }
        } ?: error("Не удалось прочитать файл")

        val title = originalName
            .removeSuffix(".fb2.zip")
            .substringBeforeLast('.')
            .replace('_', ' ')
            .trim()
            .ifBlank { "Без названия" }

        return Book(
            id = id,
            title = title,
            author = "",
            fileName = storedName,
            format = format,
            lastOpenedAt = System.currentTimeMillis(),
        )
    }

    fun saveDownloadedBook(title: String, author: String, extension: String, bytes: ByteArray): Book {
        val cleanExt = extension.lowercase().trimStart('.').ifBlank { "txt" }
        val format = BookFormat.fromFilename("book.$cleanExt")
        val id = UUID.randomUUID().toString()
        val storedName = "$id.$cleanExt"
        File(booksDir, storedName).writeBytes(bytes)

        return Book(
            id = id,
            title = title.trim().ifBlank { "Без названия" },
            author = author.trim(),
            fileName = storedName,
            format = format,
            lastOpenedAt = System.currentTimeMillis(),
        )
    }

    fun deleteBookFile(book: Book) {
        runCatching { fileOf(book).delete() }
    }

    private fun queryDisplayName(uri: Uri): String? {
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) return c.getString(idx)
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }
}
