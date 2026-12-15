package com.easyreader.app.parser

import com.easyreader.app.data.BookFormat
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

data class Block(val text: String, val heading: Boolean = false)

object BookParser {
    private val cp1251: Charset = Charset.forName("windows-1251")

    fun parse(file: File, format: BookFormat): List<Block> {
        val raw = when (format) {
            BookFormat.PDF -> listOf(Block("Документ PDF"))
            BookFormat.EPUB -> parseEpub(file)
            BookFormat.FB2 -> parseFb2(file)
            BookFormat.HTML -> parseHtml(file)
            BookFormat.DOCX -> parseDocx(file)
            BookFormat.RTF -> parseRtf(file)
            BookFormat.TXT -> parseTxt(file)
        }
        val cleaned = raw
            .map { Block(it.text.replace('\u00A0', ' ').replace(Regex("[ \t]+"), " ").trim(), it.heading) }
            .filter { it.text.isNotBlank() }

        return cleaned.ifEmpty { listOf(Block("Не удалось извлечь текст из файла.")) }
    }

    private fun parseTxt(file: File): List<Block> {
        val text = decodeTextBytes(file.readBytes())
        return splitPlainText(text)
    }

    private fun parseHtml(file: File): List<Block> {
        val html = decodeTextBytes(file.readBytes())
        val doc = Jsoup.parse(html)
        return extractHtmlBlocks(doc)
    }

    private fun parseFb2(file: File): List<Block> {
        val bytes = file.readBytes()
        val xmlBytes = if (bytes.size >= 2 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()) {
            extractFirstZipEntry(bytes) { it.lowercase().endsWith(".fb2") }
                ?: extractFirstZipEntry(bytes) { true }
                ?: bytes
        } else {
            bytes
        }

        val xmlText = decodeXmlBytes(xmlBytes)
        val doc = Jsoup.parse(xmlText, "", Parser.xmlParser())
        val bodies = doc.select("body").filter { it.attr("name").lowercase() != "notes" }
        val targetBodies = bodies.ifEmpty { doc.select("body") }

        val blocks = ArrayList<Block>()
        for (body in targetBodies) {
            collectFb2Element(body, blocks)
        }
        return blocks
    }

    private fun collectFb2Element(el: Element, out: MutableList<Block>) {
        when (el.tagName().lowercase()) {
            "title", "subtitle" -> {
                val t = el.text().trim()
                if (t.isNotBlank()) out += Block(t, heading = true)
            }
            "p" -> {
                val t = el.text().trim()
                if (t.isNotBlank()) out += Block(t, heading = false)
            }
            "poem" -> {
                val verses = el.select("v").mapNotNull { it.text().trim().takeIf { s -> s.isNotEmpty() } }
                if (verses.isNotEmpty()) out += Block(verses.joinToString("\n"), heading = false)
            }
            "empty-line" -> Unit
            else -> {
                for (child in el.children()) {
                    collectFb2Element(child, out)
                }
            }
        }
    }

    private fun parseEpub(file: File): List<Block> {
        val blocks = ArrayList<Block>()
        ZipFile(file).use { zip ->
            val orderedPaths = resolveEpubSpine(zip)
            val targets = if (orderedPaths.isNotEmpty()) {
                orderedPaths
            } else {
                zip.entries().asSequence()
                    .filter { !it.isDirectory }
                    .map { it.name }
                    .filter {
                        val l = it.lowercase()
                        l.endsWith(".xhtml") || l.endsWith(".html") || l.endsWith(".htm")
                    }
                    .sorted()
                    .toList()
            }

            for (path in targets) {
                val entry = zip.getEntry(path) ?: continue
                val bytes = zip.getInputStream(entry).use { it.readBytes() }
                val html = decodeTextBytes(bytes)
                val doc = Jsoup.parse(html)
                blocks += extractHtmlBlocks(doc)
            }
        }
        return blocks
    }

    private fun resolveEpubSpine(zip: ZipFile): List<String> {
        val containerEntry = zip.getEntry("META-INF/container.xml") ?: return emptyList()
        val containerXml = zip.getInputStream(containerEntry).use { decodeXmlBytes(it.readBytes()) }
        val containerDoc = Jsoup.parse(containerXml, "", Parser.xmlParser())
        val opfPath = containerDoc.selectFirst("rootfile")?.attr("full-path")?.takeIf { it.isNotBlank() }
            ?: return emptyList()

        val opfEntry = zip.getEntry(opfPath) ?: return emptyList()
        val opfDir = opfPath.substringBeforeLast('/', "")
        val opfXml = zip.getInputStream(opfEntry).use { decodeXmlBytes(it.readBytes()) }
        val opfDoc = Jsoup.parse(opfXml, "", Parser.xmlParser())

        val manifest = HashMap<String, String>()
        for (item in opfDoc.select("manifest > item")) {
            val id = item.attr("id")
            val href = item.attr("href")
            if (id.isNotBlank() && href.isNotBlank()) {
                val cleanHref = href.substringBefore('#')
                val fullPath = if (opfDir.isBlank()) cleanHref else "$opfDir/$cleanHref"
                manifest[id] = fullPath.replace("//", "/")
            }
        }

        val result = ArrayList<String>()
        for (ref in opfDoc.select("spine > itemref")) {
            val idref = ref.attr("idref")
            manifest[idref]?.let { result += it }
        }
        return result
    }

    private fun parseDocx(file: File): List<Block> {
        val blocks = ArrayList<Block>()
        ZipFile(file).use { zip ->
            val entry = zip.getEntry("word/document.xml") ?: return emptyList()
            val xml = zip.getInputStream(entry).use { decodeXmlBytes(it.readBytes()) }
            val doc = Jsoup.parse(xml, "", Parser.xmlParser())
            for (p in doc.select("w|p")) {
                val style = p.selectFirst("w|pStyle")?.attr("w:val").orEmpty().lowercase()
                val isHeading = style.contains("heading") || style.contains("title") || style.startsWith("заголовок")
                val text = p.select("w|t").joinToString("") { it.text() }.trim()
                if (text.isNotBlank()) blocks += Block(text, heading = isHeading)
            }
        }
        return blocks
    }

    private fun parseRtf(file: File): List<Block> {
        val raw = file.readBytes().toString(Charsets.ISO_8859_1)
        val sb = StringBuilder()
        val skipGroups = setOf("fonttbl", "colortbl", "stylesheet", "info", "pict", "header", "footer", "object")
        var i = 0
        var depth = 0
        var skipDepth = -1

        while (i < raw.length) {
            when (val ch = raw[i]) {
                '{' -> {
                    depth++
                    i++
                }
                '}' -> {
                    if (depth == skipDepth) skipDepth = -1
                    depth = (depth - 1).coerceAtLeast(0)
                    i++
                }
                '\\' -> {
                    i++
                    if (i >= raw.length) break
                    val next = raw[i]
                    when {
                        next == '\\' || next == '{' || next == '}' -> {
                            if (skipDepth == -1) sb.append(next)
                            i++
                        }
                        next == '\'' && i + 2 < raw.length -> {
                            val hex = raw.substring(i + 1, i + 3)
                            val byteVal = hex.toIntOrNull(16)
                            if (skipDepth == -1 && byteVal != null) {
                                sb.append(String(byteArrayOf(byteVal.toByte()), cp1251))
                            }
                            i += 3
                        }
                        next == '~' -> {
                            if (skipDepth == -1) sb.append(' ')
                            i++
                        }
                        next == '*' -> {
                            if (skipDepth == -1) skipDepth = depth
                            i++
                        }
                        next.isLetter() -> {
                            val start = i
                            while (i < raw.length && raw[i].isLetter()) i++
                            val word = raw.substring(start, i)
                            var sign = 1
                            var numStr = ""
                            if (i < raw.length && (raw[i] == '-' || raw[i].isDigit())) {
                                if (raw[i] == '-') {
                                    sign = -1
                                    i++
                                }
                                val numStart = i
                                while (i < raw.length && raw[i].isDigit()) i++
                                numStr = raw.substring(numStart, i)
                            }
                            if (i < raw.length && raw[i] == ' ') i++

                            if (skipDepth == -1) {
                                when {
                                    word in skipGroups -> skipDepth = depth
                                    word == "par" || word == "line" -> sb.append('\n')
                                    word == "tab" -> sb.append(' ')
                                    word == "u" && numStr.isNotEmpty() -> {
                                        var code = sign * numStr.toInt()
                                        if (code < 0) code += 65536
                                        sb.append(code.toChar())
                                        if (i < raw.length && raw[i] == '?') i++
                                    }
                                }
                            }
                        }
                        else -> i++
                    }
                }
                '\r', '\n' -> i++
                else -> {
                    if (skipDepth == -1) sb.append(ch)
                    i++
                }
            }
        }
        return splitPlainText(sb.toString())
    }

    private fun extractHtmlBlocks(doc: Document): List<Block> {
        doc.select("script, style, nav, footer, .mw-editsection, .noprint, .ws-noexport, table.navbox").remove()
        val body = doc.body() ?: return emptyList()
        val blocks = ArrayList<Block>()
        val candidates = body.select("h1, h2, h3, h4, p, li, blockquote, pre")

        if (candidates.isEmpty()) {
            return splitPlainText(body.text())
        }

        for (el in candidates) {
            if (el.parents().any { it.tagName() in setOf("p", "li", "blockquote", "h1", "h2", "h3", "h4") }) {
                continue
            }
            val text = el.text().trim()
            if (text.isBlank()) continue
            val isHeading = el.tagName().lowercase() in setOf("h1", "h2", "h3", "h4")
            blocks += Block(text, heading = isHeading)
        }
        return blocks
    }

    private fun splitPlainText(text: String): List<Block> {
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        val paragraphs = normalized.split(Regex("\n\\s*\n+")).flatMap { chunk ->
            val lines = chunk.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.size <= 1) lines
            else if (lines.all { it.length < 70 }) listOf(lines.joinToString("\n"))
            else lines
        }
        return paragraphs.map { Block(it, heading = false) }
    }

    private fun decodeXmlBytes(bytes: ByteArray): String {
        val head = bytes.take(256).toByteArray().toString(Charsets.ISO_8859_1).lowercase()
        val declared = Regex("""encoding\s*=\s*["']([^"']+)["']""").find(head)?.groupValues?.getOrNull(1)
        if (declared != null) {
            runCatching { return String(bytes, Charset.forName(declared)) }
        }
        return decodeTextBytes(bytes)
    }

    private fun decodeTextBytes(bytes: ByteArray): String {
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2) {
            if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
                return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
            }
            if (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
                return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
            }
        }

        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Throwable) {
            String(bytes, cp1251)
        }
    }

    private fun extractFirstZipEntry(zipBytes: ByteArray, predicate: (String) -> Boolean): ByteArray? {
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory && predicate(entry.name)) {
                    val out = ByteArrayOutputStream()
                    zis.copyTo(out)
                    return out.toByteArray()
                }
                entry = zis.nextEntry
            }
        }
        return null
    }
}
