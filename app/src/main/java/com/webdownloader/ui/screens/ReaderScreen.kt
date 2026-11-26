package com.webdownloader.ui.screens

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.KeyboardDoubleArrowDown
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.webdownloader.data.db.Book
import com.webdownloader.data.db.Chapter
import com.webdownloader.data.db.ChapterStatus
import com.webdownloader.data.prefs.ReaderBackground
import com.webdownloader.data.repo.LibraryRepository
import com.webdownloader.reader.ReaderCache
import com.webdownloader.ui.EmptyState
import com.webdownloader.ui.rememberContainer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private sealed interface ReaderState {
    data object Loading : ReaderState
    data class Error(val message: String) : ReaderState
    data class Ready(
        val chapter: Chapter,
        val book: Book,
        val pages: List<ReaderCache.Page>,
        val previous: Chapter?,
        val next: Chapter?,
        /** Nearest downloaded chapters, for the arrow buttons. */
        val previousDownloaded: Chapter?,
        val nextDownloaded: Chapter?,
    ) : ReaderState
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
fun ReaderScreen(
    chapterId: Long,
    onBack: () -> Unit,
    onOpenChapter: (Long) -> Unit,
    onReadOnline: (String) -> Unit,
) {
    val c = rememberContainer()
    val settings by c.settings.state.collectAsState()
    var state by remember(chapterId) { mutableStateOf<ReaderState>(ReaderState.Loading) }

    LaunchedEffect(chapterId) {
        state = try {
            val chapter = c.chapterDao.get(chapterId) ?: throw IllegalStateException("Chapter not found")
            val book = c.bookDao.get(chapter.bookId) ?: throw IllegalStateException("Book not found")
            if (chapter.status != ChapterStatus.DOWNLOADED || chapter.fileUri == null) {
                throw IllegalStateException("This chapter isn't downloaded yet.")
            }
            val pages = c.readerCache.open(chapter)
            if (pages.isEmpty()) throw IllegalStateException("The chapter file has no pages.")
            val now = System.currentTimeMillis()
            c.bookDao.touchRead(book.id, now)
            c.chapterDao.markOpened(chapter.id, now)
            ReaderState.Ready(
                chapter, book, pages,
                c.chapterDao.previous(book.id, chapter.sortIndex),
                c.chapterDao.next(book.id, chapter.sortIndex),
                c.chapterDao.previousDownloaded(book.id, chapter.sortIndex),
                c.chapterDao.nextDownloaded(book.id, chapter.sortIndex),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ReaderState.Error(e.message ?: "Couldn't open chapter")
        }
    }

    val background = when (settings.readerBackground) {
        ReaderBackground.BLACK -> Color.Black
        ReaderBackground.GRAY -> Color(0xFF3A3A3A)
        ReaderBackground.WHITE -> Color.White
    }
    val onBackground = if (settings.readerBackground == ReaderBackground.WHITE) Color.Black else Color.White

    val view = LocalView.current
    DisposableEffect(settings.keepScreenOn) {
        view.keepScreenOn = settings.keepScreenOn
        onDispose { view.keepScreenOn = false }
    }

    Box(Modifier.fillMaxSize().background(background)) {
        when (val s = state) {
            ReaderState.Loading -> CircularProgressIndicator(Modifier.align(Alignment.Center))
            is ReaderState.Error -> Box(Modifier.statusBarsPadding()) {
                EmptyState("Can't open chapter", s.message) { Button(onClick = onBack) { Text("Back") } }
            }
            is ReaderState.Ready -> ReaderContent(
                s, onBackground, settings.autoContinue, settings.autoScrollSpeed,
                onBack = onBack, onOpenChapter = onOpenChapter, onReadOnline = onReadOnline,
            )
        }
    }
}

@Composable
private fun ReaderContent(
    s: ReaderState.Ready,
    textColor: Color,
    autoContinue: Boolean,
    autoScrollSpeed: Int,
    onBack: () -> Unit,
    onOpenChapter: (Long) -> Unit,
    onReadOnline: (String) -> Unit,
) {
    val c = rememberContainer()
    val density = LocalDensity.current
    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val pageCount = s.pages.size
    // Tall webtoon strips are shown in slices; one bitmap that tall can't be drawn by the GPU.
    val slices = remember(s.pages) { slicesOf(s.pages) }
    val firstSlice = remember(slices) { IntArray(pageCount).also { a -> slices.indices.reversed().forEach { a[slices[it].page] = it } } }
    // Item 0 is the "previous chapter" header, page slices follow, then the end card.
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = firstSlice[s.chapter.lastPageRead.coerceIn(0, pageCount - 1)] + 1)
    var showUi by remember { mutableStateOf(false) }
    val currentPage by remember { derivedStateOf { slices[(listState.firstVisibleItemIndex - 1).coerceIn(0, slices.size - 1)].page } }
    val endVisible by remember { derivedStateOf { listState.layoutInfo.visibleItemsInfo.any { it.key == "end" } } }
    // Watched live: "Download more chapters" adds chapters after this one while the reader is open.
    val bookChapters by remember(s.book.id) { c.chapterDao.observeForBook(s.book.id) }.collectAsState(initial = null)
    val after = bookChapters?.let { list ->
        val i = list.indexOfFirst { it.id == s.chapter.id }
        if (i < 0) emptyList() else list.subList(i + 1, list.size)
    }
    val next = if (after == null) s.next else after.firstOrNull()
    val nextDownloaded = if (after == null) s.nextDownloaded else after.firstOrNull { it.status == ChapterStatus.DOWNLOADED }
    var more by remember(s.chapter.id) { mutableStateOf<MoreState>(MoreState.Idle) }

    DisposableEffect(showUi) {
        val window = context.findActivity()?.window
        if (window != null) {
            val controller = WindowCompat.getInsetsController(window, view)
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (showUi) controller.show(WindowInsetsCompat.Type.systemBars())
            else controller.hide(WindowInsetsCompat.Type.systemBars())
        }
        onDispose { }
    }
    DisposableEffect(Unit) {
        onDispose {
            context.findActivity()?.window?.let {
                WindowCompat.getInsetsController(it, view).show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    // Auto-scroll only ever moves down; it pauses while a finger is on the screen and stops at the end.
    var autoScroll by remember { mutableStateOf(false) }
    val dragging by listState.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(autoScroll, autoScrollSpeed) {
        if (!autoScroll) return@LaunchedEffect
        val pxPerSecond = with(density) { (autoScrollSpeed * 35).dp.toPx() }
        var last = withFrameNanos { it }
        while (isActive) {
            val now = withFrameNanos { it }
            val dy = pxPerSecond * (now - last) / 1_000_000_000f
            last = now
            if (dragging) continue
            if (!listState.canScrollForward) { autoScroll = false; break }
            try {
                listState.scrollBy(dy)
            } catch (e: CancellationException) {
                // A tap-to-page scroll interrupted this frame; keep going unless auto-scroll itself was stopped.
                if (!isActive) throw e
            }
        }
    }

    LaunchedEffect(s.chapter.id) {
        @OptIn(kotlinx.coroutines.FlowPreview::class)
        snapshotFlow { currentPage }.debounce(400).collect { c.chapterDao.saveProgress(s.chapter.id, it) }
    }
    val nextReady = next?.status == ChapterStatus.DOWNLOADED
    LaunchedEffect(endVisible) {
        if (endVisible) c.chapterDao.setRead(s.chapter.id, true)
    }
    LaunchedEffect(endVisible, nextReady) {
        if (!endVisible) return@LaunchedEffect
        val n = next
        if (autoContinue && n != null && n.status == ChapterStatus.DOWNLOADED) {
            delay(1200)
            onOpenChapter(n.id)
        }
    }

    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().pointerInput(Unit) {
                detectTapGestures { offset ->
                    val h = size.height
                    when {
                        offset.y < h * 0.25f -> scope.launch { listState.animateScrollBy(-h * 0.8f) }
                        offset.y > h * 0.75f -> scope.launch { listState.animateScrollBy(h * 0.8f) }
                        else -> showUi = !showUi
                    }
                }
            },
        ) {
            item(key = "start") {
                Column(Modifier.fillMaxWidth().statusBarsPadding().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    val prev = s.previous
                    if (prev != null) {
                        TextButton(onClick = {
                            if (prev.status == ChapterStatus.DOWNLOADED) onOpenChapter(prev.id) else onReadOnline(prev.url)
                        }) {
                            Text("← Previous: ${prev.label}" + if (prev.status != ChapterStatus.DOWNLOADED) " (online)" else "", color = textColor)
                        }
                    }
                    Text(s.chapter.label, color = textColor, style = MaterialTheme.typography.titleMedium)
                }
            }
            items(slices.size, key = { "p${slices[it].page}_${slices[it].top}" }) { i ->
                val slice = slices[i]
                val page = s.pages[slice.page]
                if (slice.whole) {
                    AsyncImage(
                        model = ImageRequest.Builder(context).data(page.file).build(),
                        contentDescription = "Page ${slice.page + 1}",
                        contentScale = ContentScale.FillWidth,
                        modifier = Modifier.fillMaxWidth().aspectRatio(page.width.toFloat() / page.height),
                    )
                } else {
                    PageSlice(page, slice)
                }
            }
            item(key = "end") {
                EndCard(s, next, more, textColor, onOpenChapter, onReadOnline) {
                    if (more == MoreState.Checking) return@EndCard
                    more = MoreState.Checking
                    scope.launch {
                        more = try {
                            // Runs in the app scope so the search finishes even if the reader is closed.
                            when (val r = c.appScope.async { c.library.downloadMore(s.chapter.id) }.await()) {
                                is LibraryRepository.MoreResult.Queued -> MoreState.Message(
                                    "Queued ${r.count} chapter${if (r.count == 1) "" else "s"} from ${r.siteName}",
                                )
                                is LibraryRepository.MoreResult.NotFound -> MoreState.Message(r.message)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            MoreState.Message(e.message ?: "Couldn't look for new chapters")
                        }
                    }
                }
            }
        }

        // Auto-scroll toggle (bottom right); it sits above the toolbar when that's shown.
        Box(
            Modifier
                .align(Alignment.BottomEnd)
                .navigationBarsPadding()
                .padding(end = 16.dp, bottom = if (showUi) 80.dp else 16.dp),
        ) {
            FilledTonalIconButton(
                onClick = { autoScroll = !autoScroll },
                colors = IconButtonDefaults.filledTonalIconButtonColors(
                    containerColor = if (autoScroll) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = 0.55f),
                    contentColor = if (autoScroll) MaterialTheme.colorScheme.onPrimary else Color.White,
                ),
                modifier = Modifier.size(48.dp),
            ) {
                Icon(Icons.Default.KeyboardDoubleArrowDown, contentDescription = if (autoScroll) "Stop auto-scroll" else "Auto-scroll")
            }
        }

        AnimatedVisibility(visible = showUi, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.align(Alignment.TopCenter)) {
            Surface(color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f)) {
                Row(Modifier.fillMaxWidth().statusBarsPadding().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                    Column(Modifier.weight(1f)) {
                        Text(s.book.title, style = MaterialTheme.typography.titleSmall, maxLines = 1)
                        Text(s.chapter.label, style = MaterialTheme.typography.bodySmall, maxLines = 1)
                    }
                }
            }
        }
        AnimatedVisibility(visible = showUi, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.align(Alignment.BottomCenter)) {
            Surface(color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f)) {
                Row(
                    Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = { s.previousDownloaded?.let { onOpenChapter(it.id) } }, enabled = s.previousDownloaded != null) {
                        Icon(Icons.Default.SkipPrevious, "Previous chapter")
                    }
                    Text("${currentPage + 1} / $pageCount", style = MaterialTheme.typography.labelMedium)
                    Slider(
                        value = currentPage.toFloat(),
                        onValueChange = { scope.launch { listState.scrollToItem(firstSlice[it.toInt().coerceIn(0, pageCount - 1)] + 1) } },
                        valueRange = 0f..(pageCount - 1).coerceAtLeast(1).toFloat(),
                        modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                    )
                    IconButton(onClick = { nextDownloaded?.let { onOpenChapter(it.id) } }, enabled = nextDownloaded != null) {
                        Icon(Icons.Default.SkipNext, "Next chapter")
                    }
                }
            }
        }
    }
}

/** A vertical band [top, bottom) of a page, in source pixels. */
private data class Slice(val page: Int, val top: Int, val bottom: Int, val whole: Boolean)

/** Pages up to 2.5x taller than wide stay whole; taller ones are cut into bands about 2x their width. */
private fun slicesOf(pages: List<ReaderCache.Page>): List<Slice> = pages.flatMapIndexed { i, p ->
    if (p.height <= p.width * 5 / 2) {
        listOf(Slice(i, 0, p.height, whole = true))
    } else {
        val band = p.width * 2
        (0 until p.height step band).map { top -> Slice(i, top, minOf(top + band, p.height), whole = false) }
    }
}

@Composable
private fun PageSlice(page: ReaderCache.Page, slice: Slice) {
    val widthPx = LocalConfiguration.current.screenWidthDp * LocalDensity.current.density
    var bitmap by remember(page.file, slice.top) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(page.file, slice.top) {
        bitmap = withContext(Dispatchers.IO) {
            runCatching {
                // Only downsample when the source is at least twice the screen width.
                var sample = 1
                while (page.width / (sample * 2) >= widthPx) sample *= 2
                val decoder = if (Build.VERSION.SDK_INT >= 31) BitmapRegionDecoder.newInstance(page.file.absolutePath)
                else @Suppress("DEPRECATION") BitmapRegionDecoder.newInstance(page.file.absolutePath, false)
                try {
                    decoder.decodeRegion(
                        Rect(0, slice.top, page.width, slice.bottom),
                        BitmapFactory.Options().apply { inSampleSize = sample },
                    )?.asImageBitmap()
                } finally {
                    decoder.recycle()
                }
            }.getOrNull()
        }
    }
    val ratio = page.width.toFloat() / (slice.bottom - slice.top)
    val b = bitmap
    if (b != null) {
        Image(b, contentDescription = null, contentScale = ContentScale.FillWidth, modifier = Modifier.fillMaxWidth().aspectRatio(ratio))
    } else {
        Spacer(Modifier.fillMaxWidth().aspectRatio(ratio))
    }
}

private sealed interface MoreState {
    data object Idle : MoreState
    data object Checking : MoreState
    data class Message(val text: String) : MoreState
}

@Composable
private fun EndCard(
    s: ReaderState.Ready,
    next: Chapter?,
    more: MoreState,
    textColor: Color,
    onOpenChapter: (Long) -> Unit,
    onReadOnline: (String) -> Unit,
    onDownloadMore: () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 24.dp, vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Finished ${s.chapter.label}", color = textColor, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        when {
            next?.status == ChapterStatus.DOWNLOADED -> {
                Button(onClick = { onOpenChapter(next.id) }, modifier = Modifier.fillMaxWidth()) { Text("Next: ${next.label} →") }
            }
            next != null && (next.status == ChapterStatus.QUEUED || next.status == ChapterStatus.DOWNLOADING) -> {
                Text("Downloading ${next.label}…", color = textColor)
                if (next.progressTotal > 0) {
                    LinearProgressIndicator(progress = { next.progressDone.toFloat() / next.progressTotal }, modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
            more == MoreState.Checking -> {
                Text("Looking for new chapters…", color = textColor)
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            else -> {
                // Caught up on everything downloaded: offer to fetch whatever comes next.
                Text(
                    if (next == null) "You're all caught up." else "Next: ${next.label} isn't downloaded",
                    color = textColor.copy(alpha = 0.7f),
                    textAlign = TextAlign.Center,
                )
                (more as? MoreState.Message)?.let {
                    Text(it.text, color = textColor, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                }
                Button(onClick = onDownloadMore, modifier = Modifier.fillMaxWidth()) { Text("Download more chapters") }
                if (next != null) {
                    OutlinedButton(onClick = { onReadOnline(next.url) }, modifier = Modifier.fillMaxWidth()) { Text("Read online") }
                }
            }
        }
        Spacer(Modifier.height(48.dp))
    }
}
