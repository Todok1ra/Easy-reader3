package com.easyreader.app.ui

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ZoomIn
import androidx.compose.material.icons.rounded.ZoomOut
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.easyreader.app.AppViewModel
import com.easyreader.app.data.Book
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.withContext
import kotlin.math.min
import kotlin.math.roundToInt

/** Thread-safe wrapper: PdfRenderer can render only one page at a time. */
private class PdfDocument(file: java.io.File) {
    private val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    private val renderer = PdfRenderer(pfd)
    private var closed = false
    private val cache = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 6).toInt()) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    val pageCount = renderer.pageCount

    /** Width / height of each page. */
    fun ratios(): List<Float> = synchronized(this) {
        (0 until pageCount).map { i ->
            if (closed) return@map 0.7f
            renderer.openPage(i).use { it.width.toFloat() / it.height.coerceAtLeast(1) }
        }
    }

    fun cached(index: Int, width: Int): Bitmap? = cache.get("$index@$width")

    fun render(index: Int, width: Int): Bitmap? = synchronized(this) {
        cache.get("$index@$width")?.let { return it }
        if (closed) return null
        renderer.openPage(index).use { page ->
            val height = (width.toLong() * page.height / page.width.coerceAtLeast(1)).toInt().coerceAtLeast(1)
            val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(android.graphics.Color.WHITE)
            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            cache.put("$index@$width", bmp)
            bmp
        }
    }

    fun close() = synchronized(this) {
        if (closed) return
        closed = true
        cache.evictAll()
        renderer.close()
        pfd.close()
    }
}

@OptIn(FlowPreview::class)
@Composable
fun PdfReader(vm: AppViewModel, book: Book, colors: ReaderColors, onBack: () -> Unit) {
    val doc = remember(book.id) { runCatching { PdfDocument(vm.library.fileOf(book)) }.getOrNull() }
    DisposableEffect(doc) { onDispose { doc?.close() } }
    var ratios by remember(book.id) { mutableStateOf<List<Float>?>(null) }
    LaunchedEffect(doc) {
        if (doc != null) ratios = withContext(Dispatchers.IO) { runCatching { doc.ratios() }.getOrNull() }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
        CompositionLocalProvider(LocalContentColor provides colors.text) { BackTopBar(book.title, onBack) }
        val r = ratios
        if (doc == null) {
            Box(Modifier.weight(1f).fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                Text("Не удалось открыть PDF", color = colors.text, fontSize = 22.sp)
            }
            return@Column
        }
        if (r == null) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = colors.accent)
            }
            return@Column
        }

        val listState = rememberLazyListState(initialFirstVisibleItemIndex = book.position.coerceIn(0, (r.size - 1).coerceAtLeast(0)))
        LaunchedEffect(listState) {
            snapshotFlow { listState.firstVisibleItemIndex }
                .debounce(700)
                .collect { vm.savePosition(book.id, it, r.size) }
        }
        DisposableEffect(Unit) { onDispose { vm.savePosition(book.id, listState.firstVisibleItemIndex, r.size) } }

        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val zoom = vm.pdfZoom
            val pageWidth = maxWidth * zoom
            val density = LocalDensity.current
            // Cap bitmap size to keep memory use reasonable.
            val renderPx = min(with(density) { pageWidth.toPx() }.roundToInt(), 2200).coerceAtLeast(200)
            Box(
                Modifier
                    .fillMaxSize()
                    .horizontalScroll(rememberScrollState()),
            ) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.width(pageWidth).fillMaxHeight(),
                    contentPadding = PaddingValues(vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(r.size) { index ->
                        var bmp by remember(index, renderPx) { mutableStateOf(doc.cached(index, renderPx)) }
                        LaunchedEffect(index, renderPx) {
                            if (bmp == null) bmp = withContext(Dispatchers.IO) { runCatching { doc.render(index, renderPx) }.getOrNull() }
                        }
                        Box(
                            Modifier
                                .width(pageWidth)
                                .aspectRatio(r[index].coerceIn(0.2f, 5f))
                                .background(Color.White),
                            contentAlignment = Alignment.Center,
                        ) {
                            val b = bmp
                            if (b != null) {
                                Image(b.asImageBitmap(), "Страница ${index + 1}", Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
                            } else {
                                CircularProgressIndicator(color = colors.accent)
                            }
                        }
                    }
                }
            }
        }

        Surface(color = colors.bar) {
            Row(
                Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ToolButton(Icons.Rounded.ZoomOut, "Мельче", colors, Modifier.weight(1f)) { vm.changePdfZoom(-0.25f) }
                Text(
                    "Стр. ${listState.firstVisibleItemIndex + 1} из ${r.size}",
                    color = colors.text,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1.4f),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
                ToolButton(Icons.Rounded.ZoomIn, "Крупнее", colors, Modifier.weight(1f)) { vm.changePdfZoom(+0.25f) }
            }
        }
    }
}
