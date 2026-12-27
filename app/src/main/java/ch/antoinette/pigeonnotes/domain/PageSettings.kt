package ch.antoinette.pigeonnotes.domain

import ch.antoinette.pigeonnotes.data.local.FileStore
import ch.antoinette.pigeonnotes.data.local.db.SyncDao
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Page settings kept only on this phone by versions before [PagePrefs.FILE]; an interface so tests can supply them. */
interface OldPagePrefs {
    /** Null when there are none (left). */
    val oldPagePrefs: Flow<PagePrefs?>
    suspend fun forgetOldPagePrefs()
}

/**
 * The page settings in the notes folder ([PagePrefs.FILE]), which sync shares with the desktop app.
 * Until [adoptOld] or the first change moves them there, those kept on the phone still count.
 */
class PageSettings(
    private val files: FileStore,
    dao: SyncDao,
    private val notes: NotesRepository,
    private val old: OldPagePrefs,
) {
    private val writing = Mutex()

    // The bookkeeping row changes with every edit here and every download.
    private val prefs: Flow<PagePrefs> = combine(dao.observe(PagePrefs.FILE), old.oldPagePrefs) { _, kept ->
        val shared = text()?.let(PagePrefs::parse) ?: PagePrefs()
        if (kept == null) shared else shared.adopt(kept)
    }.distinctUntilChanged().flowOn(Dispatchers.IO)

    /** How many rows the horizontally scrolling page tiles on the home screen use. */
    val pageRows: Flow<Int> = prefs.map { (it.rows ?: DEFAULT_PAGE_ROWS).coerceIn(ROW_RANGE) }.distinctUntilChanged()

    /** See [PagePrefs.order]. */
    val pageOrder: Flow<List<String>> = prefs.map { it.order }.distinctUntilChanged()

    /** See [PagePrefs.colors]. */
    val pageColors: Flow<Map<String, String>> = prefs.map { it.colors }.distinctUntilChanged()

    suspend fun setPageRows(rows: Int) = update { it.copy(rows = rows.coerceIn(ROW_RANGE)) }

    suspend fun setPageOrder(order: List<String>) = update { it.copy(order = order) }

    suspend fun setPageColor(page: String, accent: String) = update { it.withColor(page, accent) }

    /** Keeps the settings pointing at a page that was renamed, or drops those of a deleted one. */
    suspend fun renamePageRefs(from: String, to: String?) = update { it.renamed(from, to) }

    /**
     * Moves the settings kept on the phone into the file, where they fill in what it doesn't say.
     * To be called after a sync: before it, the file may exist on the server but not here yet.
     */
    suspend fun adoptOld() {
        if (old.oldPagePrefs.first() != null) update { it }
    }

    private suspend fun update(change: (PagePrefs) -> PagePrefs) = writing.withLock {
        val text = text()
        // A file that can't be understood is left alone rather than overwritten.
        val shared = if (text == null) PagePrefs() else PagePrefs.parse(text) ?: return@withLock
        val kept = old.oldPagePrefs.first()
        val new = change(if (kept == null) shared else shared.adopt(kept))
        if (new != shared) notes.save(PagePrefs.FILE, new.toText(text))
        if (kept != null) old.forgetOldPagePrefs()
    }

    private fun text(): String? = if (files.exists(PagePrefs.FILE)) files.read(PagePrefs.FILE) else null

    companion object {
        const val DEFAULT_PAGE_ROWS = 2
        val PAGE_ROW_OPTIONS = listOf(1, 2, 3)
        private val ROW_RANGE = PAGE_ROW_OPTIONS.first()..PAGE_ROW_OPTIONS.last()
    }
}
