package com.easyreader.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder

data class DownloadedFile(val extension: String, val bytes: ByteArray)

object OnlineCatalog {
    private const val USER_AGENT = "EasyReader/1.1 (Android; open-library-client)"
    private const val SEARCH_TIMEOUT_MS = 9_000L
    private const val DOWNLOAD_TIMEOUT_MS = 30_000

    const val SRC_WIKISOURCE = "Викитека"
    const val SRC_WIKIBOOKS = "Викиучебник"
    const val SRC_GUTENBERG = "Gutenberg"
    const val SRC_OPEN_LIBRARY = "Open Library"
    const val SRC_ARCHIVE = "Internet Archive"
    const val SRC_IMWERDEN = "ImWerden"

    /**
     * Ищет книги параллельно сразу по 6 открытым библиотекам.
     * Каждый источник изолирован по таймауту и ошибкам: если один сервер тормозит,
     * остальные всё равно отдают результаты.
     */
    suspend fun searchAll(query: String): List<OnlineBook> = withContext(Dispatchers.IO) {
        val clean = query.trim()
        if (clean.isBlank()) return@withContext emptyList()

        val hasCyrillic = clean.any { it in '\u0400'..'\u04FF' }

        coroutineScope {
            val tasks = buildList {
                add(async { safeSearch { searchMediaWiki("https://ru.wikisource.org", SRC_WIKISOURCE, clean) } })
                add(async { safeSearch { searchMediaWiki("https://ru.wikibooks.org", SRC_WIKIBOOKS, clean) } })
                add(async { safeSearch { searchGutendex(clean) } })
                add(async { safeSearch { searchOpenLibrary(clean) } })
                add(async { safeSearch { searchInternetArchive(clean) } })
                add(async { safeSearch { searchOpds(SRC_IMWERDEN, "https://imwerden.de/opds/search?searchTerm={query}", clean) } })
                if (!hasCyrillic) {
                    add(async { safeSearch { searchMediaWiki("https://en.wikisource.org", "Wikisource EN", clean) } })
                }
            }

            val combined = tasks.awaitAll()
                .flatten()
                .distinctBy { "${it.title.lowercase()}|${it.author.lowercase()}|${it.source}" }

            if (hasCyrillic) {
                combined.sortedWith(
                    compareByDescending<OnlineBook> { it.title.any { ch -> ch in '\u0400'..'\u04FF' } }
                        .thenBy { sourcePriorityRu(it.source) },
                )
            } else {
                combined
            }
        }
    }

    private fun sourcePriorityRu(source: String): Int = when (source) {
        SRC_WIKISOURCE -> 0
        SRC_IMWERDEN -> 1
        SRC_WIKIBOOKS -> 2
        SRC_GUTENBERG -> 3
        SRC_ARCHIVE -> 4
        SRC_OPEN_LIBRARY -> 5
        else -> 6
    }

    suspend fun download(book: OnlineBook): DownloadedFile = withContext(Dispatchers.IO) {
        when (val spec = book.downloadSpec) {
            is DownloadSpec.DirectUrl -> {
                val bytes = httpGetBytes(spec.url)
                if (bytes.isEmpty()) error("Пустой файл")
                DownloadedFile(spec.extension, bytes)
            }
            is DownloadSpec.MediaWikiPage -> {
                val html = downloadMediaWikiHtml(spec.apiBase, spec.pageTitle)
                DownloadedFile("html", html.toByteArray(Charsets.UTF_8))
            }
            is DownloadSpec.InternetArchive -> {
                val resolved = resolveArchiveFile(spec.identifier)
                    ?: error("Подходящий файл для скачивания не найден")
                val bytes = httpGetBytes(resolved.first)
                if (bytes.isEmpty()) error("Пустой файл")
                DownloadedFile(resolved.second, bytes)
            }
        }
    }

    private suspend fun safeSearch(block: () -> List<OnlineBook>): List<OnlineBook> =
        withTimeoutOrNull(SEARCH_TIMEOUT_MS) {
            runCatching { block() }.getOrDefault(emptyList())
        }.orEmpty()

    // --- 1 & 2. Викитека + Викиучебник (MediaWiki API, стабильно без VPN в РФ) ---
    private fun searchMediaWiki(baseUrl: String, sourceName: String, query: String): List<OnlineBook> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "$baseUrl/w/api.php?action=query&list=search&srsearch=$encoded&srnamespace=0&srlimit=12&format=json"
        val json = JSONObject(httpGetText(url))
        val items = json.optJSONObject("query")?.optJSONArray("search") ?: return emptyList()

        val result = ArrayList<OnlineBook>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val rawTitle = item.optString("title").trim()
            if (rawTitle.isBlank()) continue
            if (rawTitle.startsWith("Индекс:") || rawTitle.startsWith("Категория:")) continue

            val (cleanTitle, parsedAuthor) = splitWikisourceTitle(rawTitle)
            result += OnlineBook(
                id = "mw:$sourceName:$rawTitle",
                title = cleanTitle,
                author = parsedAuthor,
                source = sourceName,
                formatLabel = "HTML",
                downloadSpec = DownloadSpec.MediaWikiPage(baseUrl, rawTitle),
            )
        }
        return result
    }

    private fun splitWikisourceTitle(raw: String): Pair<String, String> {
        val match = Regex("""^(.+?)\s*\(([^()]{2,50})\)$""").find(raw)
        return if (match != null) {
            match.groupValues[1].trim() to match.groupValues[2].trim()
        } else {
            raw to ""
        }
    }

    private fun downloadMediaWikiHtml(baseUrl: String, pageTitle: String): String {
        val encoded = URLEncoder.encode(pageTitle, "UTF-8")
        val url = "$baseUrl/w/api.php?action=parse&page=$encoded&prop=text&redirects=1&format=json"
        val json = JSONObject(httpGetText(url))
        val htmlBody = json.optJSONObject("parse")
            ?.optJSONObject("text")
            ?.optString("*")
            .orEmpty()
        if (htmlBody.isBlank()) error("Не удалось получить текст страницы")

        val doc = Jsoup.parseBodyFragment(htmlBody)
        doc.select(".mw-editsection, .noprint, .ws-noexport, table.navbox, .toc, script, style, sup.reference").remove()
        val safeTitle = org.jsoup.nodes.Entities.escape(pageTitle)
        return "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><title>$safeTitle</title></head><body><h1>$safeTitle</h1>${doc.body().html()}</body></html>"
    }

    // --- 3. Project Gutenberg (Gutendex JSON API) ---
    private fun searchGutendex(query: String): List<OnlineBook> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "https://gutendex.com/books/?search=$encoded"
        val json = JSONObject(httpGetText(url))
        val results = json.optJSONArray("results") ?: return emptyList()

        val out = ArrayList<OnlineBook>()
        for (i in 0 until minOf(results.length(), 12)) {
            val item = results.optJSONObject(i) ?: continue
            val id = item.optInt("id", -1)
            val title = item.optString("title").trim()
            if (id < 0 || title.isBlank()) continue

            val authorsArr = item.optJSONArray("authors")
            val author = if (authorsArr != null && authorsArr.length() > 0) {
                authorsArr.optJSONObject(0)?.optString("name")?.trim().orEmpty()
            } else ""

            val formats = item.optJSONObject("formats") ?: continue
            val picked = pickGutendexFormat(formats) ?: continue

            out += OnlineBook(
                id = "gutendex:$id",
                title = title,
                author = author,
                source = SRC_GUTENBERG,
                formatLabel = picked.second.uppercase(),
                downloadSpec = DownloadSpec.DirectUrl(picked.first, picked.second),
            )
        }
        return out
    }

    private fun pickGutendexFormat(formats: JSONObject): Pair<String, String>? {
        val keys = formats.keys().asSequence().toList()
        val priorities = listOf(
            "application/epub+zip" to "epub",
            "text/html" to "html",
            "text/plain; charset=utf-8" to "txt",
            "text/plain" to "txt",
        )
        for ((prefix, ext) in priorities) {
            val key = keys.firstOrNull { it.lowercase().startsWith(prefix) && !formats.optString(it).endsWith(".zip") }
                ?: keys.firstOrNull { it.lowercase().startsWith(prefix) }
            if (key != null) {
                val link = formats.optString(key)
                if (link.startsWith("http")) return link to ext
            }
        }
        return null
    }

    // --- 4. Open Library (только полностью открытые издания) ---
    private fun searchOpenLibrary(query: String): List<OnlineBook> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "https://openlibrary.org/search.json?q=$encoded&fields=title,author_name,ia,ebook_access&limit=12"
        val json = JSONObject(httpGetText(url))
        val docs = json.optJSONArray("docs") ?: return emptyList()

        val out = ArrayList<OnlineBook>()
        for (i in 0 until docs.length()) {
            val doc = docs.optJSONObject(i) ?: continue
            if (doc.optString("ebook_access") != "public") continue
            val iaId = doc.optJSONArray("ia")?.optString(0)?.trim().orEmpty()
            val title = doc.optString("title").trim()
            if (iaId.isBlank() || title.isBlank()) continue
            val author = doc.optJSONArray("author_name")?.optString(0)?.trim().orEmpty()

            out += OnlineBook(
                id = "ol:$iaId",
                title = title,
                author = author,
                source = SRC_OPEN_LIBRARY,
                formatLabel = "EPUB/PDF",
                downloadSpec = DownloadSpec.InternetArchive(iaId),
            )
        }
        return out
    }

    // --- 5. Internet Archive (прямой поиск текстов, включая русские книги) ---
    private fun searchInternetArchive(query: String): List<OnlineBook> {
        val safeQ = query.replace("\"", "").replace("(", " ").replace(")", " ")
        val lucene = "($safeQ) AND mediatype:texts"
        val encoded = URLEncoder.encode(lucene, "UTF-8")
        val url = "https://archive.org/advancedsearch.php?q=$encoded&fl[]=identifier&fl[]=title&fl[]=creator&rows=12&page=1&output=json"
        val json = JSONObject(httpGetText(url))
        val docs = json.optJSONObject("response")?.optJSONArray("docs") ?: return emptyList()

        val out = ArrayList<OnlineBook>()
        for (i in 0 until docs.length()) {
            val doc = docs.optJSONObject(i) ?: continue
            val id = doc.optString("identifier").trim()
            val title = doc.optString("title").trim()
            if (id.isBlank() || title.isBlank()) continue

            val author = when (val c = doc.opt("creator")) {
                is JSONArray -> c.optString(0).trim()
                is String -> c.trim()
                else -> ""
            }

            out += OnlineBook(
                id = "ia:$id",
                title = title,
                author = author,
                source = SRC_ARCHIVE,
                formatLabel = "Книга",
                downloadSpec = DownloadSpec.InternetArchive(id),
            )
        }
        return out
    }

    private fun resolveArchiveFile(identifier: String): Pair<String, String>? {
        val json = JSONObject(httpGetText("https://archive.org/metadata/$identifier/files"))
        val files = json.optJSONArray("result") ?: return null

        val names = ArrayList<String>()
        for (i in 0 until files.length()) {
            val obj = files.optJSONObject(i) ?: continue
            val name = obj.optString("name")
            if (name.isBlank()) continue
            val lower = name.lowercase()
            if (lower.contains("_meta.") || lower.contains("_files.") || lower.contains("_archive.")) continue
            names += name
        }

        val checks: List<Pair<(String) -> Boolean, String>> = listOf(
            { s: String -> s.endsWith(".fb2.zip") } to "fb2.zip",
            { s: String -> s.endsWith(".fb2") } to "fb2",
            { s: String -> s.endsWith(".epub") } to "epub",
            { s: String -> s.endsWith(".txt") && !s.endsWith("_djvu.txt") } to "txt",
            { s: String -> s.endsWith(".pdf") } to "pdf",
            { s: String -> s.endsWith("_djvu.txt") } to "txt",
        )

        for ((predicate, ext) in checks) {
            val match = names.firstOrNull { predicate(it.lowercase()) }
            if (match != null) {
                val encodedPath = match.split("/").joinToString("/") {
                    URLEncoder.encode(it, "UTF-8").replace("+", "%20")
                }
                return "https://archive.org/download/$identifier/$encodedPath" to ext
            }
        }
        return null
    }

    // --- 6. Универсальный OPDS-движок (Atom XML) ---
    private fun searchOpds(sourceName: String, urlTemplate: String, query: String): List<OnlineBook> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = urlTemplate.replace("{query}", encoded)
        val xml = httpGetText(url)
        val doc = Jsoup.parse(xml, url, Parser.xmlParser())
        val baseUri = URI(url)

        val out = ArrayList<OnlineBook>()
        for (entry in doc.select("entry").take(12)) {
            val title = entry.selectFirst("title")?.text()?.trim().orEmpty()
            if (title.isBlank()) continue
            val author = entry.select("author > name").joinToString(", ") { it.text().trim() }

            val links = entry.select("link[href]")
            val picked = pickOpdsLink(links) ?: continue
            val absUrl = runCatching { baseUri.resolve(picked.first).toString() }.getOrNull() ?: continue

            out += OnlineBook(
                id = "opds:$sourceName:$absUrl",
                title = title,
                author = author,
                source = sourceName,
                formatLabel = picked.second.uppercase(),
                downloadSpec = DownloadSpec.DirectUrl(absUrl, picked.second),
            )
        }
        return out
    }

    private fun pickOpdsLink(links: org.jsoup.select.Elements): Pair<String, String>? {
        val priorities = listOf(
            "application/fb2+zip" to "fb2.zip",
            "application/fb2+xml" to "fb2",
            "application/x-fictionbook+xml" to "fb2",
            "application/epub+zip" to "epub",
            "text/plain" to "txt",
            "application/pdf" to "pdf",
        )
        val acq = links.filter {
            val rel = it.attr("rel").lowercase()
            rel.isBlank() || rel.contains("acquisition")
        }
        for ((mime, ext) in priorities) {
            val match = acq.firstOrNull { it.attr("type").lowercase().contains(mime) }
            if (match != null) return match.attr("href") to ext
        }
        return null
    }

    private fun httpGetText(url: String): String = String(httpGetBytes(url), Charsets.UTF_8)

    private fun httpGetBytes(url: String, redirectsLeft: Int = 5): ByteArray {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 9_000
            readTimeout = DOWNLOAD_TIMEOUT_MS
            instanceFollowRedirects = false
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept-Charset", "UTF-8")
        }
        try {
            val code = conn.responseCode
            if (code in 300..399 && redirectsLeft > 0) {
                val loc = conn.getHeaderField("Location")
                if (!loc.isNullOrBlank()) {
                    val nextUrl = URI(url).resolve(loc).toString()
                    conn.disconnect()
                    return httpGetBytes(nextUrl, redirectsLeft - 1)
                }
            }
            if (code !in 200..299) error("HTTP $code")
            return conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }
}
