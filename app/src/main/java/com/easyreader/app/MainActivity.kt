package com.easyreader.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.core.content.IntentCompat
import com.easyreader.app.ui.LibraryScreen
import com.easyreader.app.ui.ReaderScreen
import com.easyreader.app.ui.SearchScreen
import com.easyreader.app.ui.theme.EasyReaderTheme

class MainActivity : ComponentActivity() {
    private val vm: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) handleIntent(intent)
        setContent {
            EasyReaderTheme { App(vm) }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    /** A book file opened from another app ("Открыть с помощью…" or "Поделиться"). */
    private fun handleIntent(intent: Intent?) {
        val uri: Uri = when (intent?.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            else -> null
        } ?: return
        vm.importUri(uri, openAfter = true)
    }
}

@Composable
private fun App(vm: AppViewModel) {
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(vm.message) {
        val msg = vm.message ?: return@LaunchedEffect
        vm.message = null
        snackbar.showSnackbar(msg, withDismissAction = true, duration = SnackbarDuration.Long)
    }

    when (val screen = vm.screen) {
        Screen.Library -> LibraryScreen(vm, snackbar)
        Screen.Search -> {
            BackHandler { vm.screen = Screen.Library }
            SearchScreen(vm, snackbar) { vm.screen = Screen.Library }
        }
        is Screen.Reader -> {
            val book = vm.books.firstOrNull { it.id == screen.bookId }
            if (book == null) {
                LaunchedEffect(Unit) { vm.screen = Screen.Library }
            } else {
                BackHandler { vm.screen = Screen.Library }
                ReaderScreen(vm, book) { vm.screen = Screen.Library }
            }
        }
    }
}
