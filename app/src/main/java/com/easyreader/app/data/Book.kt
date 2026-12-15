package com.easyreader.app.data

enum class BookFormat(val ext: String, val label: String) {
    EPUB("epub", "EPUB"),
    FB2("fb2", "FB2"),
    PDF("pdf", "PDF"),
    TXT("txt", "TXT"),
    DOCX("docx", "DOCX"),
    RTF("rtf", "RTF"),
    HTML("html", "HTML");

    companion object {
        fun fromFilename(name: String): BookFormat {
            val lower = name.lowercase()
            return when {
                lower.endsWith(".epub") -> EPUB
                lower.endsWith(".fb2.zip") || lower.endsWith(".fb2") -> FB2
                lower.endsWith(".pdf") -> PDF
                lower.endsWith(".docx") -> DOCX
                lower.endsWith(".rtf") -> RTF
                lower.endsWith(".html") || lower.endsWith(".htm") || lower.endsWith(".xhtml") -> HTML
                else -> TXT
            }
        }
    }
}

data class Book(
    val id: String,
    val title: String,
    val author: String,
    val fileName: String,
    val format: BookFormat,
    val position: Int = 0,
    val total: Int = 0,
    val lastOpenedAt: Long = 0L,
) {
    val progressPercent: Int
        get() = when {
            total <= 1 -> if (lastOpenedAt > 0L) 100 else 0
            else -> ((position.toFloat() / (total - 1).coerceAtLeast(1)) * 100f).toInt().coerceIn(0, 100)
        }
}

data class OnlineBook(
    val id: String,
    val title: String,
    val author: String,
    val source: String,
    val formatLabel: String,
    val downloadSpec: DownloadSpec,
)

sealed interface DownloadSpec {
    data class DirectUrl(val url: String, val extension: String) : DownloadSpec
    data class MediaWikiPage(val apiBase: String, val pageTitle: String) : DownloadSpec
    data class InternetArchive(val identifier: String) : DownloadSpec
}
