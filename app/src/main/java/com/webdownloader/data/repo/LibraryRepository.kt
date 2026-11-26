package com.webdownloader.data.repo

import android.net.Uri
import androidx.room.withTransaction
import com.webdownloader.AppContainer
import com.webdownloader.data.db.Book
import com.webdownloader.data.db.Chapter
import com.webdownloader.data.db.ChapterStatus
import com.webdownloader.data.db.Quality
import com.webdownloader.extraction.ExtractResult
import com.webdownloader.extraction.ExtractedChapter
import com.webdownloader.extraction.WebViewExtractor
import com.webdownloader.search.SearchQuery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.File

class LibraryRepository(private val c: AppContainer) {
    companion object {
        const val READ_RETENTION_DAYS = 30
    }

    data class UpsertResult(val bookId: Long, val newChapters: Int, val created: Boolean)

    @Serializable
    private data class BookJson(val title: String, val sourceUrl: String, val chapters: List<ChapterJson>)

    @Serializable
    private data class ChapterJson(val label: String, val number: Double?, val url: String, val downloaded: Boolean, val read: Boolean)

    sealed interface MoreResult {
        data class Queued(val count: Int, val siteName: String) : MoreResult
        data class NotFound(val message: String) : MoreResult
    }

    fun hostOf(url: String): String = Uri.parse(url).host.orEmpty().removePrefix("www.")

    fun canonical(url: String): String = url.substringBefore('#').trimEnd('/')

    fun cleanTitle(raw: String?, fallbackUrl: String): String {
        var t = raw.orEmpty().replace(Regex("\\s+"), " ").trim()
        // Drop a trailing " - Site Name" / " | Site Name".
        Regex("^(.{2,}?)\\s+[|–—-]\\s+[^|–—-]{1,40}$").find(t)?.let { t = it.groupValues[1].trim() }
        if (t.isEmpty()) t = Uri.parse(fallbackUrl).lastPathSegment ?: "Untitled"
        return t
    }

    fun sanitize(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|{}\\[\\]]"), "")
            .replace(Regex("\\s+"), " ")
            .trim().trimEnd('.')
            .take(100)
            .ifEmpty { "Untitled" }

    fun formatNumber(n: Double): String = if (n % 1.0 == 0.0) n.toLong().toString() else n.toString()

    fun labelFor(ch: ExtractedChapter): String {
        val label = ch.label.trim()
        if (label.isNotEmpty() && label.any { it.isDigit() }) return label
        ch.number?.let { return "Chapter ${formatNumber(it)}" }
        return label.ifEmpty { ch.url.substringAfterLast('/') }
    }

    /** Ascending reading order: by chapter number, falling back to reversed page order. */
    fun sortChapters(list: List<ExtractedChapter>): List<ExtractedChapter> {
        val unique = list.map { it.copy(url = canonical(it.url)) }.distinctBy { it.url }
        if (unique.none { it.number != null }) return unique.reversed()
        return unique.withIndex()
            .sortedWith(compareBy({ it.value.number == null }, { it.value.number ?: 0.0 }, { -it.index }))
            .map { it.value }
    }

    private suspend fun uniqueFolder(base: String): String {
        var name = base
        var i = 2
        while (c.bookDao.countFolder(name) > 0) name = "$base (${i++})"
        return name
    }

    suspend fun upsertSeries(seriesUrl: String, result: ExtractResult): UpsertResult = withContext(Dispatchers.IO) {
        val url = canonical(seriesUrl)
        val now = System.currentTimeMillis()
        val fresh = sortChapters(result.chapters)
        val freshUrls = fresh.map { it.url }.toSet()

        var created = false
        var newCount = 0
        val book = c.db.withTransaction {
            val existing = c.bookDao.findByUrl(url)
            val book = existing ?: run {
                created = true
                val title = cleanTitle(result.title, url)
                val b = Book(
                    title = title,
                    sourceUrl = url,
                    sourceHost = Uri.parse(url).host.orEmpty(),
                    coverUrl = result.cover,
                    folderName = uniqueFolder(sanitize(title)),
                    addedAt = now,
                    updatedAt = now,
                )
                b.copy(id = c.bookDao.insert(b))
            }
            val old = c.chapterDao.forBook(book.id).associateBy { it.url }
            val ownHost = hostOf(book.sourceUrl)
            // Chapters taken from another site when this one was behind; the source's own copy replaces them
            // unless they're already downloaded.
            val alternates = old.values.filter { it.number != null && hostOf(it.url) != ownHost }.associateBy { it.number }
            val matched = mutableSetOf<Long>()

            data class Row(val url: String, val number: Double?, val label: String, val existing: Chapter?)
            val rows = fresh.map { ch ->
                val existing = old[ch.url] ?: alternates[ch.number]?.takeIf { it.id !in matched }?.let { alt ->
                    matched += alt.id
                    val keep = alt.status == ChapterStatus.DOWNLOADED || alt.status == ChapterStatus.QUEUED || alt.status == ChapterStatus.DOWNLOADING
                    if (keep) alt else alt.copy(url = ch.url, status = ChapterStatus.NOT_DOWNLOADED, error = null)
                }
                Row(existing?.url ?: ch.url, ch.number, labelFor(ch), existing)
            } + old.values.filter { it.url !in freshUrls && it.id !in matched }.map { Row(it.url, it.number, it.label, it) }
            val ordered = rows.withIndex()
                .sortedWith(compareBy({ it.value.number == null }, { it.value.number ?: 0.0 }, { it.index }))
                .map { it.value }

            val inserts = mutableListOf<Chapter>()
            val updates = mutableListOf<Chapter>()
            ordered.forEachIndexed { i, r ->
                if (r.existing == null) {
                    newCount++
                    inserts += Chapter(bookId = book.id, url = r.url, number = r.number, label = r.label, sortIndex = i)
                } else {
                    updates += r.existing.copy(sortIndex = i, label = r.label, number = r.number, removedFromSource = r.url !in freshUrls && hostOf(r.url) == ownHost)
                }
            }
            c.chapterDao.updateAll(updates)
            c.chapterDao.insertAll(inserts)
            val updated = book.copy(updatedAt = now, lastCheckedAt = now, coverUrl = book.coverUrl ?: result.cover)
            c.bookDao.update(updated)
            updated
        }
        if (book.coverPath == null && book.coverUrl != null) fetchCover(book, result.url)
        runCatching { writeBookJson(book.id) }
        UpsertResult(book.id, if (created) 0 else newCount, created)
    }

    private suspend fun fetchCover(book: Book, referer: String) {
        runCatching {
            val bytes = c.http.get(book.coverUrl!!, referer)
            val dir = File(c.app.filesDir, "covers").apply { mkdirs() }
            val file = File(dir, "${book.id}.img")
            file.writeBytes(bytes)
            c.bookDao.get(book.id)?.let { c.bookDao.update(it.copy(coverPath = file.absolutePath)) }
        }
    }

    /** File name such as "Chapter 007.cbz" or "Chapter 120 - S3 END.cbz". */
    fun chapterFileName(chapter: Chapter, all: List<Chapter>): String {
        val maxNumber = all.mapNotNull { it.number }.maxOrNull() ?: 0.0
        val pad = if (maxNumber >= 1000) 4 else 3
        val extra = chapter.label
            .replace(Regex("(?i)(chapter|chap|ch\\.?|episode|ep\\.?)\\s*\\d+(\\.\\d+)?"), "")
            .replace(Regex("[{}\\[\\]()]"), " ")
            .trim(' ', '-', ':', '–', '|', '.')
            .replace(Regex("\\s+"), " ")
        val base = chapter.number?.let {
            val whole = it.toLong().toString().padStart(pad, '0')
            "Chapter " + if (it % 1.0 == 0.0) whole else whole + "." + formatNumber(it).substringAfter('.')
        } ?: "Chapter %0${pad}d".format(chapter.sortIndex + 1)
        val name = if (extra.isNotEmpty() && extra.any { it.isLetterOrDigit() }) "$base - $extra" else base
        return sanitize(name) + ".cbz"
    }

    suspend fun writeBookJson(bookId: Long) = withContext(Dispatchers.IO) {
        val book = c.bookDao.get(bookId) ?: return@withContext
        val chapters = c.chapterDao.forBook(bookId)
        val data = BookJson(
            book.title, book.sourceUrl,
            chapters.map { ChapterJson(it.label, it.number, it.url, it.status == ChapterStatus.DOWNLOADED, it.isRead) },
        )
        val tmp = File(c.app.cacheDir, "book-$bookId.json")
        tmp.writeText(c.json.encodeToString(BookJson.serializer(), data))
        c.storage.saveFile(book.folderName, "book.json", tmp)
        tmp.delete()
    }

    /**
     * Finds and queues the chapters after [chapterId] that aren't downloaded yet. The book's own site is checked
     * first so chapter numbering lines up; another site is only used when the own site has nothing newer or
     * can't be reached.
     */
    suspend fun downloadMore(chapterId: Long): MoreResult = withContext(Dispatchers.IO) {
        val start = c.chapterDao.get(chapterId) ?: return@withContext MoreResult.NotFound("Chapter not found")
        val book = c.bookDao.get(start.bookId) ?: return@withContext MoreResult.NotFound("Book not found")
        val ownHost = hostOf(book.sourceUrl)

        val sourceOk = try {
            val result = c.extractor.extract(book.sourceUrl, WebViewExtractor.Mode.SERIES)
            if (!result.challenge && result.chapters.isNotEmpty()) {
                upsertSeries(book.sourceUrl, result)
                true
            } else false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }

        suspend fun pending(): List<Chapter> {
            val current = c.chapterDao.get(chapterId) ?: return emptyList()
            return c.chapterDao.forBook(book.id).filter {
                it.sortIndex > current.sortIndex && !it.removedFromSource &&
                    (it.status == ChapterStatus.NOT_DOWNLOADED || it.status == ChapterStatus.FAILED)
            }
        }

        suspend fun queueAll(list: List<Chapter>, siteName: String): MoreResult {
            queue(list.map { it.id })
            c.chapterDao.moveToFront(list.first().id)
            return MoreResult.Queued(list.size, siteName)
        }

        val own = pending()
        if (sourceOk && own.isNotEmpty()) return@withContext queueAll(own, ownHost)

        val all = c.chapterDao.forBook(book.id)
        val current = all.firstOrNull { it.id == chapterId } ?: start
        // With the own site up, the other site only adds chapters beyond the last one it lists; when it's down,
        // anything after the current chapter that isn't downloaded yet may be taken from the other site.
        val above = if (sourceOk) all.mapNotNull { it.number }.maxOrNull() else current.number
            ?: all.filter { it.status == ChapterStatus.DOWNLOADED }.mapNotNull { it.number }.maxOrNull()
        val alternate = above?.let { findAlternate(book, it) }
        if (alternate != null) {
            addAlternateChapters(book, alternate.chapters)
            val list = pending()
            if (list.isNotEmpty()) return@withContext queueAll(list, alternate.siteName)
        }
        if (own.isNotEmpty()) return@withContext queueAll(own, ownHost)
        MoreResult.NotFound(
            if (sourceOk) "No new chapters yet on $ownHost or other sites"
            else "Couldn't reach $ownHost, and no other site has newer chapters"
        )
    }

    private data class Alternate(val siteName: String, val chapters: List<ExtractedChapter>)

    private fun titleKey(title: String) = title.lowercase().replace("&", "and").filter { it.isLetterOrDigit() }

    /** Searches the other sites for the same title and returns its chapters numbered above [above], if any. */
    private suspend fun findAlternate(book: Book, above: Double): Alternate? {
        val key = titleKey(book.title)
        if (key.isEmpty()) return null
        val ownHost = hostOf(book.sourceUrl)
        val candidates = coroutineScope {
            c.search.sources.map { source ->
                async {
                    withTimeoutOrNull(30_000) {
                        runCatching { source.search(SearchQuery(book.title, emptySet()), 1).items }.getOrNull()
                    }.orEmpty()
                }
            }.awaitAll()
        }.flatten().filter { hostOf(it.url) != ownHost && titleKey(it.title) == key }

        for (item in candidates) {
            val result = try {
                withTimeoutOrNull(90_000) { c.extractor.extract(item.url, WebViewExtractor.Mode.SERIES) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            } ?: continue
            if (result.challenge) continue
            val newer = sortChapters(result.chapters).filter { (it.number ?: return@filter false) > above }
            if (newer.isNotEmpty()) return Alternate(item.siteName, newer)
        }
        return null
    }

    /** Adds chapters from another site, filling numbers the book lacks or hasn't downloaded, then re-sorts. */
    private suspend fun addAlternateChapters(book: Book, chapters: List<ExtractedChapter>) {
        c.db.withTransaction {
            val rows = c.chapterDao.forBook(book.id)
            val urls = rows.mapTo(HashSet()) { it.url }
            val byNumber = rows.filter { it.number != null }.groupBy { it.number }
            val inserts = mutableListOf<Chapter>()
            val updates = mutableListOf<Chapter>()
            for (ch in chapters) {
                if (ch.url in urls) continue
                val same = byNumber[ch.number]
                if (same == null) {
                    inserts += Chapter(bookId = book.id, url = ch.url, number = ch.number, label = labelFor(ch), sortIndex = rows.size + inserts.size)
                } else if (same.none { it.status == ChapterStatus.DOWNLOADED || it.status == ChapterStatus.QUEUED || it.status == ChapterStatus.DOWNLOADING }) {
                    updates += same.first().copy(url = ch.url, label = labelFor(ch), status = ChapterStatus.NOT_DOWNLOADED, error = null, removedFromSource = false)
                }
            }
            c.chapterDao.updateAll(updates)
            c.chapterDao.insertAll(inserts)
            val sorted = c.chapterDao.forBook(book.id).withIndex()
                .sortedWith(compareBy({ it.value.number == null }, { it.value.number ?: 0.0 }, { it.index }))
                .mapIndexed { i, row -> row.value.copy(sortIndex = i) }
            c.chapterDao.updateAll(sorted)
            c.bookDao.get(book.id)?.let { c.bookDao.update(it.copy(updatedAt = System.currentTimeMillis())) }
        }
        runCatching { writeBookJson(book.id) }
    }

    suspend fun queue(ids: List<Long>, quality: Quality? = null) {
        if (ids.isEmpty()) return
        c.chapterDao.queue(ids, System.currentTimeMillis(), quality?.name)
        c.downloads.enqueue()
    }

    suspend fun cancel(chapter: Chapter) {
        c.chapterDao.cancel(chapter.id)
        if (chapter.status == ChapterStatus.DOWNLOADING) c.downloads.restart()
    }

    suspend fun deleteDownload(chapter: Chapter) {
        chapter.fileUri?.let { c.storage.delete(it) }
        c.chapterDao.update(
            chapter.copy(status = ChapterStatus.NOT_DOWNLOADED, fileUri = null, sizeBytes = null, pageCount = null, quality = null),
        )
    }

    /** Deletes the files of chapters that were marked read more than [READ_RETENTION_DAYS] days ago, if enabled. */
    suspend fun removeOldReadChapters() = withContext(Dispatchers.IO) {
        if (!c.settings.current().autoDeleteRead) return@withContext
        val cutoff = System.currentTimeMillis() - READ_RETENTION_DAYS * 24L * 60 * 60 * 1000
        c.chapterDao.downloadedReadBefore(cutoff).forEach { runCatching { deleteDownload(it) } }
    }

    suspend fun deleteBook(book: Book, deleteFiles: Boolean) {
        val chapters = c.chapterDao.forBook(book.id)
        if (chapters.any { it.status == ChapterStatus.DOWNLOADING }) c.downloads.restart()
        if (deleteFiles) {
            chapters.mapNotNull { it.fileUri }.forEach { c.storage.delete(it) }
            runCatching { c.storage.deleteBookFolder(book.folderName) }
        }
        book.coverPath?.let { File(it).delete() }
        c.bookDao.delete(book)
    }
}
