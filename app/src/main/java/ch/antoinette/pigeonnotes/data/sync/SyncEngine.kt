package ch.antoinette.pigeonnotes.data.sync

import android.util.Log
import ch.antoinette.pigeonnotes.data.local.FileStore
import ch.antoinette.pigeonnotes.data.local.Account
import ch.antoinette.pigeonnotes.data.local.AccountSource
import ch.antoinette.pigeonnotes.data.local.db.LocalState
import ch.antoinette.pigeonnotes.data.local.db.SyncDao
import ch.antoinette.pigeonnotes.data.local.db.SyncEntry
import ch.antoinette.pigeonnotes.data.remote.DavEntry
import ch.antoinette.pigeonnotes.data.remote.DavException
import ch.antoinette.pigeonnotes.data.remote.WebDavClient
import ch.antoinette.pigeonnotes.domain.NoteText
import ch.antoinette.pigeonnotes.domain.PagePrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

sealed interface SyncStatus {
    data object NotConfigured : SyncStatus
    data object Idle : SyncStatus
    data class Syncing(val detail: String) : SyncStatus
    data object Offline : SyncStatus
    data class Error(val message: String) : SyncStatus
}

/**
 * Offline-first, ETag-driven synchronisation of the local mirror with the server.
 *
 * Walk: PROPFIND Depth 1 from the root, descending only into directories whose ETag differs from
 * the one we last recorded (Nextcloud propagates ETag changes upward). Entries under unwalked
 * directories are assumed unchanged remotely, so local changes there still get pushed.
 */
class SyncEngine(
    private val settings: AccountSource,
    private val dao: SyncDao,
    private val files: FileStore,
    private val http: OkHttpClient,
    private val scope: CoroutineScope,
) {
    private val mutex = Mutex()
    private var rerunRequested = false
    private var debounceJob: Job? = null
    private var holds = 0
    private var deferred = false

    private val _status = MutableStateFlow<SyncStatus>(SyncStatus.Idle)
    val status: StateFlow<SyncStatus> = _status

    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log

    /** Schedule a sync; repeated calls within [delayMillis] collapse into one run. */
    fun requestSync(delayMillis: Long = 0) {
        if (holds > 0) {
            deferred = true; return
        }
        debounceJob?.cancel()
        debounceJob = scope.launch {
            if (delayMillis > 0) delay(delayMillis)
            sync()
        }
    }

    /**
     * Suspends syncing while a note is open for editing, so a half-typed note is neither uploaded
     * mid-sentence nor overwritten by a download. Every request made meanwhile runs on [release].
     */
    fun hold() {
        holds++
    }

    fun release() {
        holds = (holds - 1).coerceAtLeast(0)
        if (holds == 0 && deferred) {
            deferred = false
            requestSync()
        }
    }

    /** Runs one full sync. Safe to call concurrently: a second caller queues one re-run. */
    suspend fun sync(): SyncStatus {
        if (holds > 0) {
            deferred = true
            return _status.value
        }
        if (mutex.isLocked) {
            rerunRequested = true
            return _status.value
        }
        return mutex.withLock {
            do {
                rerunRequested = false
                runOnce()
            } while (rerunRequested)
            _status.value
        }
    }

    private suspend fun runOnce() {
        val account = settings.currentAccount()
        if (account == null) {
            _status.value = SyncStatus.NotConfigured; return
        }
        _status.value = SyncStatus.Syncing("Checking server…")
        try {
            val dav = WebDavClient(http, if (account.userId == null) resolveUserId(account) else account)
            val stats = Pass(dav).run()
            settings.markSynced()
            _status.value = SyncStatus.Idle
            log("done: ${stats.downloaded}↓ ${stats.uploaded}↑ ${stats.conflicts} conflicts, ${stats.propfinds} PROPFIND")
        } catch (e: DavException) {
            val msg = if (e.code == 401) "Unauthorized – log in again" else e.message ?: "HTTP ${e.code}"
            _status.value = SyncStatus.Error(msg)
            log("error: $msg")
        } catch (e: IOException) {
            _status.value = SyncStatus.Offline
            log("offline: ${e.message}")
        } catch (e: Exception) {
            _status.value = SyncStatus.Error(e.message ?: e.javaClass.simpleName)
            log("error: ${e.message}")
            runCatching { Log.e(TAG, "sync failed", e) }
        }
    }

    /**
     * Looks up the user id for the WebDAV path, once per login. Accounts saved before the app stored
     * it synced through the login name, so their mirror is checked against the new path first.
     */
    private suspend fun resolveUserId(account: Account): Account {
        val userId = WebDavClient(http, account).fetchUserId()
        val resolved = account.copy(userId = userId)
        if (userId != account.loginName) checkSameNotes(WebDavClient(http, resolved))
        settings.saveUserId(account, userId)
        log("user id: $userId")
        return resolved
    }

    /**
     * Stops the sync when most of what was synced at the top level is missing from the server folder.
     * That means it is a different folder, and syncing would delete the local notes as "removed remotely".
     */
    private suspend fun checkSameNotes(dav: WebDavClient) {
        val synced = dao.all().filter { it.baseEtag != null && it.path.isNotEmpty() && '/' !in it.path }
        if (synced.isEmpty()) return
        val onServer = dav.propfind("", depth = 1).map { it.path }.toSet()
        val missing = synced.count { it.path !in onServer }
        check(missing * 2 <= synced.size) {
            "The notes folder on the server looks like a different one ($missing of ${synced.size} known " +
                "files and folders are missing). Nothing was changed on either side."
        }
    }

    private class Stats {
        var downloaded = 0; var uploaded = 0; var conflicts = 0; var propfinds = 0
    }

    private inner class Pass(private val dav: WebDavClient) {
        private val stats = Stats()
        private val local = HashMap<String, SyncEntry>()
        private val remote = HashMap<String, DavEntry>()
        private val walkedDirs = HashSet<String>()
        /** Directories with a failed entry beneath them; their ETag is not advanced so the next pass revisits them. */
        private val errorDirs = HashSet<String>()

        suspend fun run(): Stats {
            dao.all().forEach { local[it.path] = it }
            walk("")

            // Every path either side knows about; directories first (shallow to deep) so MKCOL precedes PUT,
            // then files, then directory deletions last.
            val paths = (local.keys + remote.keys).distinct()
            val dirSet = paths.filter { (local[it]?.isDir ?: remote[it]?.isDir) == true }.toSet()
            val dirs = dirSet.sortedBy { it.count { c -> c == '/' } }
            val fileset = paths.filter { it !in dirSet }.sorted()

            for (p in dirs) if (local[p]?.localState != LocalState.DELETED) process(p)
            for (p in fileset) process(p)
            for (p in dirs.asReversed()) if (local[p]?.localState == LocalState.DELETED) process(p)

            // Only now record the walked directories' ETags: an ETag is a promise that everything
            // beneath it is in sync, which a failed child would break.
            for (d in walkedDirs) {
                val e = local[d] ?: continue
                val rEtag = remote[d]?.etag ?: continue
                if (e.localState == LocalState.CLEAN && e.baseEtag != rEtag && d !in errorDirs) save(e.copy(baseEtag = rEtag))
            }
            return stats
        }

        private fun markError(path: String) {
            var p = path
            while (true) {
                p = if ('/' in p) p.substringBeforeLast('/') else ""
                errorDirs += p
                if (p.isEmpty()) break
            }
        }

        private suspend fun walk(dir: String) {
            _status.value = SyncStatus.Syncing("Listing ${dir.ifEmpty { "/" }}")
            stats.propfinds++
            val entries = dav.propfind(dir, depth = 1)
            walkedDirs += dir
            for (e in entries) {
                if (e.path.isNotEmpty() && e.name.startsWith(".")) continue // .obsidian, .ztr-directory, …
                remote[e.path] = e
            }
            for (e in entries) {
                if (!e.isDir || e.path == dir || e.path.isEmpty() || e.name.startsWith(".")) continue
                val known = local[e.path]
                val unchanged = known != null && known.localState != LocalState.NEW && known.baseEtag == e.etag
                if (!unchanged) walk(e.path)
            }
        }

        /** Remote ETag for [path] as far as this pass can tell (assumed unchanged under unwalked dirs). */
        private fun remoteEtag(path: String, entry: SyncEntry?): String? {
            val parent = if ('/' in path) path.substringBeforeLast('/') else ""
            return if (parent in walkedDirs || path in walkedDirs || path.isEmpty()) remote[path]?.etag else entry?.baseEtag
        }

        private suspend fun process(path: String) {
            val entry = local[path]
            val isDir = entry?.isDir ?: remote[path]?.isDir ?: false
            val rEtag = remoteEtag(path, entry)
            val action = SyncDecision.decide(entry?.localState, entry?.baseEtag, rEtag, isDir, entry?.movedFrom)
            if (action == Action.None) return
            try {
                execute(path, entry, rEtag, isDir, action)
                entry?.let { if (it.syncError != null) local[path]?.let { cur -> save(cur.copy(syncError = null)) } }
            } catch (e: DavException) {
                if (e.code == 401 || e.code >= 500) throw e
                log("$path: ${e.message}")
                markError(path)
                (local[path] ?: entry)?.let { save(it.copy(syncError = e.message)) }
            }
        }

        private suspend fun execute(path: String, entry: SyncEntry?, rEtag: String?, isDir: Boolean, action: Action) {
            when (action) {
                Action.None -> Unit

                Action.Download -> if (isDir) {
                    files.mkdir(path)
                    // ETag recorded at the end of the pass, once the children are known to be in sync.
                    save(SyncEntry(path, isDir = true, baseEtag = null, localState = LocalState.CLEAN))
                } else download(path, rEtag)

                Action.DeleteLocal -> if (isDir) deleteLocalDir(path) else {
                    log("$path: removed remotely, deleting local copy")
                    files.delete(path); files.pruneEmptyParents(path)
                    drop(path)
                }

                Action.DropEntry -> drop(path)

                is Action.Upload -> upload(path, entry!!, action.ifMatch, action.ifNoneMatch)

                Action.CreateRemoteDir -> {
                    dav.mkcol(path)
                    val etag = dav.propfind(path, depth = 0).firstOrNull()?.etag
                    save(entry!!.copy(localState = LocalState.CLEAN, baseEtag = etag))
                }

                Action.Conflict -> conflict(path, entry!!, rEtag)

                is Action.DeleteRemote -> {
                    _status.value = SyncStatus.Syncing("Deleting $path")
                    try {
                        dav.delete(path, ifMatch = action.ifMatch, isDir = isDir)
                        drop(path)
                        if (isDir) local.keys.filter { it.startsWith("$path/") }.forEach { drop(it) }
                        log("$path: deleted remotely")
                    } catch (e: DavException) {
                        if (e.isPreconditionFailed) keepRemote(path, entry!!, isDir) else throw e
                    }
                }

                Action.KeepRemote -> keepRemote(path, entry!!, isDir)

                is Action.MoveRemote -> moveRemote(path, entry!!, action.from)
            }
        }

        /**
         * A folder is gone from the server. What the server knew of it goes here too, but not what
         * was written since: such notes, the assets next to them and their folders become new and
         * bring the folder back.
         */
        private suspend fun deleteLocalDir(path: String) {
            // Not from [local]: a note may have been saved since the pass started.
            val inside = dao.underPrefix("$path/")
            val pending = inside.filter { it.localState == LocalState.NEW || it.localState == LocalState.MODIFIED }
            if (pending.isEmpty()) {
                log("$path: removed remotely, deleting local copy")
                files.delete(path); files.pruneEmptyParents(path)
                drop(path)
                inside.forEach { drop(it.path) }
                return
            }
            log("$path: removed remotely, keeping what was not synced yet")
            val assets = pending.filter { it.isNote }.map { it.path.dropLast(".md".length) + ".assets/" }
            val kept = inside
                .filter { e -> e in pending || !e.isDir && e.localState == LocalState.CLEAN && assets.any { e.path.startsWith(it) } }
                .mapTo(HashSet()) { it.path }
            for (e in inside) {
                val keep = e.path in kept || e.isDir && kept.any { it.startsWith(e.path + "/") }
                when {
                    !keep -> {
                        files.delete(e.path); drop(e.path)
                    }
                    e.localState == LocalState.NEW -> save(e)
                    else -> save(e.copy(localState = LocalState.NEW, baseEtag = null, movedFrom = null))
                }
            }
            // The pass goes on with the folders inside and then the files, so all of it goes up now.
            dav.mkcol(path)
            save(local.getValue(path).copy(localState = LocalState.CLEAN, baseEtag = fetchEtag(path), syncError = null))
        }

        private suspend fun download(path: String, etag: String?) {
            _status.value = SyncStatus.Syncing("Downloading $path")
            val f = files.file(path)
            val newEtag = dav.download(path, f) ?: etag
            // Keep the server's modification time so the list shows when the note was edited, not synced.
            remote[path]?.modified?.takeIf { it > 0 }?.let { f.setLastModified(it) }
            stats.downloaded++
            save(indexed(SyncEntry(path, isDir = false, baseEtag = newEtag, localState = LocalState.CLEAN)))
        }

        private suspend fun upload(path: String, entry: SyncEntry, ifMatch: String?, ifNoneMatch: Boolean) {
            val f = files.file(path)
            if (!f.exists()) {
                drop(path); return
            }
            _status.value = SyncStatus.Syncing("Uploading $path")
            // The row may have been edited since the pass started; take its current shape so the
            // CLEAN mark below only applies if nothing changed while the bytes were in flight.
            val seen = dao.get(path) ?: entry
            try {
                val etag = dav.upload(path, f, ifMatch, ifNoneMatch, f.lastModified(), contentTypeFor(path))
                stats.uploaded++
                dao.markUploaded(path, etag ?: fetchEtag(path), seen.modified)
                dao.get(path)?.let { local[path] = it }
                log("$path: uploaded")
            } catch (e: DavException) {
                if (e.isPreconditionFailed) conflict(path, entry, fetchEtag(path)) else throw e
            }
        }

        private suspend fun fetchEtag(path: String): String? = dav.propfind(path, depth = 0).firstOrNull()?.etag

        /** Keep both: local content moves to a "(conflict …)" sibling that is uploaded as new; remote wins the original name. */
        private suspend fun conflict(path: String, entry: SyncEntry, rEtag: String?) {
            _status.value = SyncStatus.Syncing("Resolving conflict $path")
            val localFile = files.file(path)
            val tmp = File(localFile.parentFile, ".${localFile.name}.remote")
            val newEtag = dav.download(path, tmp) ?: rEtag
            if (localFile.exists() && tmp.readBytes().contentEquals(localFile.readBytes())) {
                tmp.delete()
                save(entry.copy(localState = LocalState.CLEAN, baseEtag = newEtag, movedFrom = null, syncError = null))
                return
            }
            // Settings, not writing: a second copy would be of no use, so the later one counts.
            if (path == PagePrefs.FILE && localFile.exists()) {
                if (localFile.lastModified() > (remote[path]?.modified ?: 0L)) {
                    tmp.delete()
                    upload(path, entry, ifMatch = newEtag, ifNoneMatch = false)
                } else {
                    tmp.renameTo(localFile)
                    remote[path]?.modified?.takeIf { it > 0 }?.let { localFile.setLastModified(it) }
                    save(indexed(SyncEntry(path, isDir = false, baseEtag = newEtag, localState = LocalState.CLEAN)))
                }
                return
            }
            stats.conflicts++
            val conflictPath = conflictName(path)
            if (localFile.exists()) files.move(path, conflictPath)
            tmp.renameTo(localFile)
            remote[path]?.modified?.takeIf { it > 0 }?.let { localFile.setLastModified(it) }
            save(indexed(SyncEntry(path, isDir = false, baseEtag = newEtag, localState = LocalState.CLEAN)))
            val copy = indexed(SyncEntry(conflictPath, isDir = false, baseEtag = null, localState = LocalState.NEW))
            save(copy)
            log("$path: conflict, local copy kept as ${copy.name}")
            upload(conflictPath, copy, ifMatch = null, ifNoneMatch = true)
        }

        private suspend fun keepRemote(path: String, entry: SyncEntry, isDir: Boolean) {
            log("$path: changed remotely, cancelling local delete")
            if (isDir) {
                files.mkdir(path)
                save(entry.copy(localState = LocalState.CLEAN, baseEtag = remote[path]?.etag, syncError = null))
            } else download(path, remote[path]?.etag)
        }

        /**
         * Local rename. The repository already re-keyed the bookkeeping: [entry] is NEW at [path],
         * the row at [from] is DELETED, and children of a renamed directory are NEW at their new paths.
         * A remote MOVE is only attempted when the source is untouched on the server; otherwise we fall
         * back to plain creation here and let the DELETED row at [from] resolve on its own.
         */
        private suspend fun moveRemote(path: String, entry: SyncEntry, from: String) {
            val old = local[from]
            val oldRemote = remoteEtag(from, old)
            val sourceUntouched = old != null && old.localState == LocalState.DELETED &&
                old.baseEtag != null && oldRemote == old.baseEtag
            var moved = false
            if (sourceUntouched) {
                _status.value = SyncStatus.Syncing("Moving $from → $path")
                try {
                    dav.move(from, path, isDir = entry.isDir); moved = true
                } catch (e: DavException) {
                    if (!(e.isNotFound || e.isPreconditionFailed || e.isConflict)) throw e
                }
            }
            if (!moved) {
                if (entry.isDir) {
                    dav.mkcol(path)
                    save(entry.copy(localState = LocalState.CLEAN, baseEtag = fetchEtag(path), movedFrom = null, syncError = null))
                } else {
                    upload(path, entry.copy(movedFrom = null), ifMatch = null, ifNoneMatch = true)
                }
                return
            }
            drop(from)
            // The pass's listing still shows the source; forget it so the old path is not "downloaded".
            remote.remove(from)
            if (entry.isDir) remote.keys.filter { it.startsWith("$from/") }.forEach { remote.remove(it) }
            if (entry.isDir) {
                val listing = dav.propfind(path, depth = 1)
                stats.propfinds++
                for (child in listing) {
                    if (child.path == path) continue
                    local[child.path]?.let { save(it.copy(localState = LocalState.CLEAN, baseEtag = child.etag, movedFrom = null, syncError = null)) }
                }
                local.keys.filter { it.startsWith("$from/") }.forEach { drop(it) }
                val dirEtag = listing.firstOrNull { it.path == path }?.etag
                save(entry.copy(localState = LocalState.CLEAN, baseEtag = dirEtag, movedFrom = null, syncError = null))
            } else {
                save(entry.copy(localState = LocalState.CLEAN, baseEtag = fetchEtag(path), movedFrom = null, syncError = null))
            }
            log("$from → $path: moved remotely")
        }

        private fun indexed(e: SyncEntry): SyncEntry {
            val f = files.file(e.path)
            if (!e.isNote) return e.copy(modified = f.lastModified(), size = f.length())
            val text = runCatching { f.readText() }.getOrDefault("")
            val (title, preview) = NoteText.index(e.path, text)
            return e.copy(title = title, preview = preview, modified = f.lastModified(), size = f.length())
        }

        private suspend fun save(e: SyncEntry) {
            local[e.path] = e; dao.upsert(e)
        }

        private suspend fun drop(path: String) {
            local.remove(path); dao.delete(path)
        }
    }

    private fun log(line: String) {
        runCatching { Log.d(TAG, line) } // android.util.Log is a stub in JVM unit tests
        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"))
        _log.update { (listOf("$stamp $line") + it).take(200) }
    }

    companion object {
        private const val TAG = "SyncEngine"

        fun conflictName(path: String): String {
            val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH-mm"))
            val dir = if ('/' in path) path.substringBeforeLast('/') + "/" else ""
            val name = path.substringAfterLast('/')
            val dot = name.lastIndexOf('.')
            val (stem, ext) = if (dot > 0) name.substring(0, dot) to name.substring(dot) else name to ""
            return "$dir$stem (conflict $stamp)$ext"
        }

        fun contentTypeFor(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
            "md" -> "text/markdown; charset=utf-8"
            "txt" -> "text/plain; charset=utf-8"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "svg" -> "image/svg+xml"
            "pdf" -> "application/pdf"
            else -> "application/octet-stream"
        }
    }
}
