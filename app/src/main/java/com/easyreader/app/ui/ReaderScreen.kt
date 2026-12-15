package com.easyreader.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Contrast
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.TextDecrease
import androidx.compose.material.icons.rounded.TextIncrease
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.easyreader.app.AppViewModel
import com.easyreader.app.THEME_DARK
import com.easyreader.app.THEME_SEPIA
import com.easyreader.app.data.Book
import com.easyreader.app.data.BookFormat
import com.easyreader.app.parser.Block
import com.easyreader.app.ui.theme.SystemBars
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

data class ReaderColors(val background: Color, val text: Color, val bar: Color, val accent: Color, val highlight: Color)

fun readerColors(theme: Int) = when (theme) {
    THEME_SEPIA -> ReaderColors(Color(0xFFF6EEDC), Color(0xFF2E2416), Color(0xFFEBDFC4), Color(0xFF8A4B14), Color(0xFFF0D9A8))
    THEME_DARK -> ReaderColors(Color(0xFF121212), Color(0xFFE8E6E1), Color(0xFF222222), Color(0xFFFFB68F), Color(0xFF3A3020))
    else -> ReaderColors(Color(0xFFFFFFFF), Color(0xFF111111), Color(0xFFF0F0F3), Color(0xFF2B4FC4), Color(0xFFDDE3FF))
}

private val themeNames = listOf("Белый", "Тёплый", "Тёмный")

@Composable
fun ReaderScreen(vm: AppViewModel, book: Book, onBack: () -> Unit) {
    val colors = readerColors(vm.readerTheme)
    SystemBars(lightBackground = vm.readerTheme != THEME_DARK)

    if (book.format == BookFormat.PDF) {
        PdfReader(vm, book, colors, onBack)
        return
    }

    var blocks by remember(book.id) { mutableStateOf<List<Block>?>(null) }
    var error by remember(book.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(book.id) {
        try {
            blocks = withContext(Dispatchers.IO) { vm.library.loadBlocks(book) }
        } catch (e: Throwable) {
            error = "Не удалось открыть книгу"
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
        CompositionLocalProvider(LocalContentColor provides colors.text) { BackTopBar(book.title, onBack) }
        val b = blocks
        when {
            error != null -> CenterMessage(error!!, colors)
            b == null -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = colors.accent)
            }
            else -> TextReader(vm, book, b, colors, Modifier.weight(1f))
        }
    }
}

@Composable
private fun CenterMessage(text: String, colors: ReaderColors) {
    Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Text(text, color = colors.text, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
    }
}

@OptIn(FlowPreview::class)
@Composable
private fun TextReader(vm: AppViewModel, book: Book, blocks: List<Block>, colors: ReaderColors, modifier: Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = book.position.coerceIn(0, blocks.lastIndex))
    val fontSize = vm.fontSize

    // Remember the reading position.
    fun currentPosition(state: LazyListState) =
        if (!state.canScrollForward) blocks.lastIndex else state.firstVisibleItemIndex
    LaunchedEffect(listState) {
        snapshotFlow { currentPosition(listState) }
            .debounce(700)
            .collect { vm.savePosition(book.id, it, blocks.size) }
    }
    DisposableEffect(Unit) {
        onDispose { vm.savePosition(book.id, currentPosition(listState), blocks.size) }
    }

    // Read aloud.
    val locale = remember(blocks) {
        val sample = blocks.take(50).joinToString(" ") { it.text }
        val cyr = sample.count { it in '\u0400'..'\u04FF' }
        val lat = sample.count { it in 'a'..'z' || it in 'A'..'Z' }
        if (cyr >= lat) Locale("ru", "RU") else Locale.ENGLISH
    }
    var speakingIndex by remember { mutableIntStateOf(-1) }
    val speaker = remember { Speaker(context) }
    DisposableEffect(speaker) { onDispose { speaker.shutdown() } }
    speaker.onParagraphFinished = { finished ->
        if (finished == speakingIndex) {
            val next = finished + 1
            if (next < blocks.size) {
                speakingIndex = next
                speaker.speak(next, blocks[next].text, locale)
                val visible = listState.layoutInfo.visibleItemsInfo
                if (visible.isNotEmpty() && next > visible.last().index - 1) {
                    scope.launch { listState.animateScrollToItem(next) }
                }
            } else {
                speakingIndex = -1
            }
        }
    }
    speaker.onError = {
        speakingIndex = -1
        vm.message = "Озвучка недоступна. Проверьте настройки синтеза речи в телефоне."
    }

    // Short hint after changing the text size.
    var sizeHintAt by remember { mutableLongStateOf(0L) }
    var showSizeHint by remember { mutableStateOf(false) }
    LaunchedEffect(sizeHintAt) {
        if (sizeHintAt == 0L) return@LaunchedEffect
        showSizeHint = true
        delay(1300)
        showSizeHint = false
    }

    val progress by remember(blocks) {
        derivedStateOf {
            if (blocks.size <= 1) 1f
            else (currentPosition(listState).toFloat() / blocks.lastIndex).coerceIn(0f, 1f)
        }
    }

    Column(modifier.fillMaxWidth()) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        // Tap the bottom part of the screen to go forward, the top part to go back.
                        detectTapGestures { offset ->
                            val h = size.height.toFloat()
                            scope.launch {
                                when {
                                    offset.y > h * 0.6f -> listState.animateScrollBy(h * 0.85f)
                                    offset.y < h * 0.4f -> listState.animateScrollBy(-h * 0.85f)
                                }
                            }
                        }
                    },
                contentPadding = PaddingValues(horizontal = 22.dp, vertical = 16.dp),
            ) {
                itemsIndexed(blocks) { index, block ->
                    val highlighted = index == speakingIndex
                    val bg = if (highlighted) Modifier.background(colors.highlight, RoundedCornerShape(8.dp)) else Modifier
                    if (block.heading) {
                        Text(
                            block.text,
                            color = colors.text,
                            fontSize = (fontSize * 1.25f).sp,
                            lineHeight = (fontSize * 1.6f).sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Serif,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = (fontSize * 1.2f).dp, bottom = (fontSize * 0.6f).dp)
                                .then(bg),
                        )
                    } else {
                        Text(
                            block.text,
                            color = colors.text,
                            fontSize = fontSize.sp,
                            lineHeight = (fontSize * 1.55f).sp,
                            fontFamily = FontFamily.Serif,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = (fontSize * 0.7f).dp)
                                .then(bg),
                        )
                    }
                }
            }

            androidx.compose.animation.AnimatedVisibility(
                visible = showSizeHint,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.align(Alignment.Center),
                label = "sizeHint",
            ) {
                Surface(shape = RoundedCornerShape(20.dp), color = colors.bar, shadowElevation = 6.dp) {
                    Text(
                        "Размер текста: $fontSize",
                        color = colors.text,
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 28.dp, vertical = 18.dp),
                    )
                }
            }
        }

        // Bottom toolbar.
        Surface(color = colors.bar) {
            Column(Modifier.navigationBarsPadding()) {
                Row(
                    Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier.weight(1f).height(6.dp),
                        color = colors.accent,
                        trackColor = colors.text.copy(alpha = 0.15f),
                        strokeCap = StrokeCap.Round,
                    )
                    Spacer(Modifier.size(14.dp))
                    Text("${(progress * 100).toInt()}%", color = colors.text, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                }
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    ToolButton(Icons.Rounded.TextDecrease, "Мельче", colors, Modifier.weight(1f)) {
                        vm.changeFontSize(-2); sizeHintAt = System.nanoTime()
                    }
                    ToolButton(Icons.Rounded.TextIncrease, "Крупнее", colors, Modifier.weight(1f)) {
                        vm.changeFontSize(+2); sizeHintAt = System.nanoTime()
                    }
                    ToolButton(Icons.Rounded.Contrast, themeNames[vm.readerTheme], colors, Modifier.weight(1f)) {
                        vm.nextReaderTheme()
                    }
                    if (speakingIndex >= 0) {
                        ToolButton(Icons.Rounded.Stop, "Стоп", colors, Modifier.weight(1f)) {
                            speakingIndex = -1
                            speaker.stop()
                        }
                    } else {
                        ToolButton(Icons.Rounded.VolumeUp, "Вслух", colors, Modifier.weight(1f)) {
                            val start = listState.firstVisibleItemIndex.coerceIn(0, blocks.lastIndex)
                            speakingIndex = start
                            speaker.speak(start, blocks[start].text, locale)
                        }
                    }
                }
            }
        }
    }
}

/** Big toolbar button: icon with a text label underneath. */
@Composable
fun ToolButton(icon: ImageVector, label: String, colors: ReaderColors, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = Color.Transparent,
        contentColor = colors.text,
        modifier = modifier.heightIn(min = 76.dp),
    ) {
        Column(
            Modifier.padding(vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(32.dp), tint = colors.accent)
            Spacer(Modifier.height(4.dp))
            Text(label, fontSize = 16.sp, fontWeight = FontWeight.Medium, maxLines = 1)
        }
    }
}
