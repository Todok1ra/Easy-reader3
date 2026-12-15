package com.easyreader.app

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.easyreader.app.data.Book
import com.easyreader.app.data.BookLibrary
import com.easyreader.app.data.OnlineBook
import com.easyreader.app.data.OnlineCatalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

const val THEME_LIGHT = 0
const val THEME_SEPIA = 1
const val THEME_DARK = 2

sealed interface Screen {
    data object Library : Screen
    data object Search : Screen
    data class Reader(val bookId: String) : Screen
}

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("easyreader_prefs", Context.MODE_PRIVATE)
    val library = BookLibrary(app)

    var screen by mutableStateOf<Screen>(Screen.Library)
    var message by mutableStateOf<String?>(null)

    var books by mutableStateOf<List<Book>>(emptyList())
        private set

    var fontSize by mutableIntStateOf(prefs.getInt("font_size", 24).coerceIn(14, 60))
        private set
    var readerTheme by mutableIntStateOf(prefs.getInt("reader_theme", THEME_LIGHT).coerceIn(0, 2))
        private set
    var pdfZoom by mutableFloatStateOf(prefs.getFloat("pdf_zoom", 1f).coerceIn(1f, 3f))
        private set

    var searchQuery by mutableStateOf("")
    var searchResults by mutableStateOf<List<OnlineBook>>(emptyList())
        private set
    var isSearching by mutableStateOf(false)
        private set
    var hasSearched by mutableStateOf(false)
        private set
    var downloadingBookId by mutableStateOf<String?>(null)
        private set

    private var searchJob: Job? = null

    init {
        viewModelScope.launch {
            books = withContext(Dispatchers.IO) { library.loadBooks() }
        }
    }

    val lastReadBook: Book?
        get() = books.maxByOrNull { it.lastOpenedAt }?.takeIf { it.lastOpenedAt > 0L }

    fun openBook(bookId: String) {
        val now = System.currentTimeMillis()
        books = books.map { if (it.id == bookId) it.copy(lastOpenedAt = now) else it }
            .sortedByDescending { it.lastOpenedAt }
        persistBooks()
        screen = Screen.Reader(bookId)
    }

    fun deleteBook(book: Book) {
        books = books.filterNot { it.id == book.id }
        viewModelScope.launch(Dispatchers.IO) {
            library.deleteBookFile(book)
            library.saveBooks(books)
        }
        message = "Книга удалена"
    }

    fun importUri(uri: Uri, openAfter: Boolean = false) {
        viewModelScope.launch {
            try {
                val added = withContext(Dispatchers.IO) { library.importFromUri(uri) }
                books = (listOf(added) + books).sortedByDescending { it.lastOpenedAt }
                persistBooks()
                if (openAfter) {
                    screen = Screen.Reader(added.id)
                } else {
                    message = "Книга добавлена: ${added.title}"
                }
            } catch (_: Throwable) {
                message = "Не удалось открыть этот файл"
            }
        }
    }

    fun savePosition(bookId: String, position: Int, total: Int) {
        val current = books.firstOrNull { it.id == bookId } ?: return
        if (current.position == position && current.total == total) return
        val updated = books.map {
            if (it.id == bookId) it.copy(position = position, total = total, lastOpenedAt = System.currentTimeMillis())
            else it
        }
        books = updated
        persistBooks()
    }

    fun changeFontSize(delta: Int) {
        fontSize = (fontSize + delta).coerceIn(14, 60)
        prefs.edit().putInt("font_size", fontSize).apply()
    }

    fun nextReaderTheme() {
        readerTheme = (readerTheme + 1) % 3
        prefs.edit().putInt("reader_theme", readerTheme).apply()
    }

    fun changePdfZoom(delta: Float) {
        pdfZoom = (pdfZoom + delta).coerceIn(1f, 3f)
        prefs.edit().putFloat("pdf_zoom", pdfZoom).apply()
    }

    fun searchOnline(query: String = searchQuery) {
        val q = query.trim()
        searchQuery = q
        if (q.isBlank()) return
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            isSearching = true
            hasSearched = true
            try {
                searchResults = OnlineCatalog.searchAll(q)
            } catch (_: Throwable) {
                searchResults = emptyList()
                message = "Ошибка поиска. Проверьте интернет."
            } finally {
                isSearching = false
            }
        }
    }

    fun downloadOnlineBook(book: OnlineBook) {
        if (downloadingBookId != null) return
        downloadingBookId = book.id
        viewModelScope.launch {
            try {
                val downloaded = OnlineCatalog.download(book)
                val saved = withContext(Dispatchers.IO) {
                    library.saveDownloadedBook(book.title, book.author, downloaded.extension, downloaded.bytes)
                }
                books = (listOf(saved) + books).sortedByDescending { it.lastOpenedAt }
                persistBooks()
                screen = Screen.Reader(saved.id)
            } catch (_: Throwable) {
                message = "Не удалось скачать книгу. Попробуйте другой вариант из списка."
            } finally {
                downloadingBookId = null
            }
        }
    }

    private fun persistBooks() {
        val snapshot = books
        viewModelScope.launch(Dispatchers.IO) {
            library.saveBooks(snapshot)
        }
    }
}
