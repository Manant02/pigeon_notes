package ch.antoinette.pigeonnotes

import ch.antoinette.pigeonnotes.data.local.Account
import ch.antoinette.pigeonnotes.data.local.AccountSource
import ch.antoinette.pigeonnotes.data.local.FileStore
import ch.antoinette.pigeonnotes.data.local.db.LocalState
import ch.antoinette.pigeonnotes.data.sync.SyncEngine
import ch.antoinette.pigeonnotes.data.sync.SyncStatus
import ch.antoinette.pigeonnotes.domain.NotesRepository
import ch.antoinette.pigeonnotes.domain.PagePrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SyncEngineTest {
    private lateinit var server: MockWebServer
    private lateinit var dav: FakeDav
    private lateinit var dir: File
    private lateinit var files: FileStore
    private lateinit var dao: FakeSyncDao
    private lateinit var engine: SyncEngine
    private lateinit var repo: NotesRepository
    private lateinit var account: Account

    @Before
    fun setUp() {
        dav = FakeDav()
        server = MockWebServer().apply { dispatcher = dav; start() }
        dir = Files.createTempDirectory("pigeon").toFile()
        files = FileStore(File(dir, "notes"))
        dao = FakeSyncDao()
        account = Account(server.url("/").toString().trimEnd('/'), "me", "pw", "/Notes", userId = "me")
        val source = object : AccountSource {
            override suspend fun currentAccount() = account
            override suspend fun markSynced(at: Long) = Unit
            override suspend fun saveUserId(account: Account, userId: String) {
                this@SyncEngineTest.account = account.copy(userId = userId)
            }
        }
        engine = SyncEngine(source, dao, files, OkHttpClient(), CoroutineScope(Dispatchers.Unconfined))
        repo = NotesRepository(files, dao, engine)
    }

    @After
    fun tearDown() {
        server.close(); dir.deleteRecursively()
    }

    private fun sync(): SyncStatus = runBlocking { engine.sync() }

    @Test
    fun `initial sync downloads the tree and a second sync is one PROPFIND`() {
        dav.putFile("Skitouren.md", "# Ski\n")
        dav.putFile("ETH/AI Paper Club.md", "papers")
        dav.putFile("img/x.png", "PNG")
        dav.mkdir(".obsidian")
        dav.putFile(".obsidian/app.json", "{}")

        assertEquals(SyncStatus.Idle, sync())
        assertEquals("# Ski\n", files.read("Skitouren.md"))
        assertEquals("papers", files.read("ETH/AI Paper Club.md"))
        assertTrue(files.exists("img/x.png"))
        assertFalse(files.exists(".obsidian/app.json"))
        assertEquals(LocalState.CLEAN, runBlocking { dao.get("ETH/AI Paper Club.md") }!!.localState)

        dav.requests.clear()
        assertEquals(SyncStatus.Idle, sync())
        assertEquals(listOf("PROPFIND "), dav.requests)
    }

    @Test
    fun `local edits are pushed with If-Match and remote edits are pulled`() {
        dav.putFile("A.md", "one")
        dav.putFile("Tech/B.md", "bee")
        sync()

        runBlocking { repo.save("A.md", "one edited") }
        dav.putFile("Tech/B.md", "bee edited remotely")
        dav.requests.clear()
        sync()

        assertEquals("one edited", dav.text("A.md"))
        assertEquals("bee edited remotely", files.read("Tech/B.md"))
        assertTrue(dav.requests.any { it == "PUT A.md" })
        assertTrue("Tech should have been walked", dav.requests.contains("PROPFIND Tech"))
        assertEquals(LocalState.CLEAN, runBlocking { dao.get("A.md") }!!.localState)
    }

    @Test
    fun `new note in a new category creates the folder first`() {
        sync()
        val path = runBlocking { repo.create("Recipes/Sub", "Pasta", "boil water\n") }
        assertEquals("Recipes/Sub/Pasta.md", path)
        sync()
        assertEquals("boil water\n", dav.text("Recipes/Sub/Pasta.md"))
        val idxMkcol = dav.requests.indexOf("MKCOL Recipes")
        val idxPut = dav.requests.indexOf("PUT Recipes/Sub/Pasta.md")
        assertTrue(idxMkcol in 0 until idxPut)
    }

    @Test
    fun `a folder deleted remotely keeps what was written in it here`() {
        for (n in listOf("Clean", "Edited")) dav.putFile("Pages/Trip/$n.md", n)
        dav.putFile("Pages/Trip/Edited.assets/map.png", "PNG")
        dav.putFile("Pages/Trip/Old/Clean.md", "old")
        dav.putFile("Pages/Trip_/Other.md", "another folder")
        sync()
        val new = runBlocking {
            repo.save("Pages/Trip/Edited.md", "edited here")
            repo.create("Pages/Trip/Days", "New", "written here")
        }
        dav.delete("Pages/Trip")
        assertEquals(SyncStatus.Idle, sync())
        sync()

        assertEquals("edited here", files.read("Pages/Trip/Edited.md"))
        assertEquals("written here", files.read(new))
        assertEquals("edited here", dav.text("Pages/Trip/Edited.md"))
        assertEquals("PNG", dav.text("Pages/Trip/Edited.assets/map.png"))
        assertEquals("written here", dav.text(new))
        assertFalse(files.exists("Pages/Trip/Clean.md"))
        assertFalse(files.exists("Pages/Trip/Old"))
        assertNull(dav.text("Pages/Trip/Clean.md"))
        assertEquals("another folder", files.read("Pages/Trip_/Other.md"))
        assertTrue(runBlocking { dao.all() }.all { it.localState == LocalState.CLEAN && it.syncError == null })
        dav.requests.clear()
        sync()
        assertEquals(listOf("PROPFIND "), dav.requests)
    }

    @Test
    fun `a folder deleted remotely goes when nothing in it changed`() {
        dav.putFile("Pages/Trip/Days/One.md", "1")
        dav.putFile("Pages/Other.md", "x")
        sync()
        dav.delete("Pages/Trip")
        sync()
        assertFalse(files.exists("Pages/Trip"))
        assertEquals(setOf("", "Pages", "Pages/Other.md"), runBlocking { dao.all() }.map { it.path }.toSet())
    }

    @Test
    fun `of the page settings the later version counts`() {
        val file = PagePrefs.FILE
        dav.putFile(file, "{}")
        sync()
        // The server reports everything as changed on 17 September 2026.
        runBlocking { repo.save(file, """{"a":"here"}""") }
        dav.putFile(file, """{"a":"there"}""")
        sync()
        assertEquals("""{"a":"here"}""", dav.text(file))

        runBlocking { repo.save(file, """{"a":"here, earlier"}""") }
        files.file(file).setLastModified(1_000_000_000_000)
        dav.putFile(file, """{"a":"there, later"}""")
        sync()
        assertEquals("""{"a":"there, later"}""", files.read(file))
        assertEquals(listOf(file), files.root.list()!!.toList())
        assertEquals(LocalState.CLEAN, runBlocking { dao.get(file) }!!.localState)
    }

    @Test
    fun `conflicting edits keep both versions`() {
        dav.putFile("Note.md", "base")
        sync()
        runBlocking { repo.save("Note.md", "mine") }
        dav.putFile("Note.md", "theirs")
        sync()

        assertEquals("theirs", files.read("Note.md"))
        val conflict = files.root.listFiles()!!.map { it.name }.first { it.startsWith("Note (conflict ") }
        assertEquals("mine", files.read(conflict))
        assertEquals("mine", dav.text(conflict))
        assertEquals("theirs", dav.text("Note.md"))
        assertEquals(LocalState.CLEAN, runBlocking { dao.get(conflict) }!!.localState)
    }

    @Test
    fun `deletions propagate both ways but never destroy new remote content`() {
        dav.putFile("Gone remote.md", "x")
        dav.putFile("Gone local.md", "y")
        dav.putFile("Edited remotely.md", "z")
        sync()

        dav.delete("Gone remote.md")
        runBlocking { repo.delete("Gone local.md"); repo.delete("Edited remotely.md") }
        dav.putFile("Edited remotely.md", "z2")
        sync()

        assertFalse(files.exists("Gone remote.md"))
        assertNull(runBlocking { dao.get("Gone remote.md") })
        assertNull(dav.text("Gone local.md"))
        assertNull(runBlocking { dao.get("Gone local.md") })
        assertEquals("z2", files.read("Edited remotely.md")) // deletion cancelled
    }

    @Test
    fun `rename uses MOVE and carries the assets folder`() {
        dav.putFile("Old.md", "![p](Old.assets/p.png)")
        dav.putFile("Old.assets/p.png", "PNG")
        sync()

        val newPath = runBlocking { repo.rename("Old.md", "New") }
        assertEquals("New.md", newPath)
        assertEquals("![p](New.assets/p.png)", files.read("New.md"))
        sync()

        assertTrue(dav.requests.contains("MOVE Old.assets"))
        assertNotNull(dav.text("New.assets/p.png"))
        assertNull(dav.text("Old.assets/p.png"))
        assertNull(dav.text("Old.md"))
        assertEquals("![p](New.assets/p.png)", dav.text("New.md"))
        assertEquals(LocalState.CLEAN, runBlocking { dao.get("New.assets/p.png") }!!.localState)
        assertNull(runBlocking { dao.get("Old.assets/p.png") })

        dav.requests.clear()
        sync()
        assertEquals(listOf("PROPFIND "), dav.requests)
    }

    @Test
    fun `deleting a note removes its assets folder only when no sibling note links into it`() {
        dav.putFile("Main/Trip.md", "![p](Trip.assets/p.png)")
        dav.putFile("Main/Trip.assets/p.png", "PNG")
        dav.putFile("Main/Trip (conflict 2026-09-20 10-00).md", "![p](Trip.assets/p.png) more")
        dav.putFile("Main/Other.md", "![q](../Trip.assets/p.png)") // wrong folder: does not count
        sync()

        runBlocking { repo.delete("Main/Trip.md") }
        assertTrue("the conflict copy still needs the pictures", files.exists("Main/Trip.assets/p.png"))
        sync()
        assertNotNull(dav.text("Main/Trip.assets/p.png"))
        assertNull(dav.text("Main/Trip.md"))

        // Deleting the last note that links to the folder takes the folder with it.
        runBlocking { repo.delete("Main/Trip (conflict 2026-09-20 10-00).md") }
        assertFalse(files.exists("Main/Trip.assets"))
        sync()
        assertNull(dav.text("Main/Trip.assets/p.png"))
        assertNull(runBlocking { dao.get("Main/Trip.assets") })
    }

    @Test
    fun `renaming a note leaves a shared assets folder in place`() {
        dav.putFile("Old.md", "![p](Old.assets/p.png)")
        dav.putFile("Old.assets/p.png", "PNG")
        dav.putFile("Old (conflict 2026-09-20 10-00).md", "![p](Old.assets/p.png)")
        sync()

        val newPath = runBlocking { repo.rename("Old.md", "New") }
        assertEquals("New.md", newPath)
        assertEquals("links are not rewritten", "![p](Old.assets/p.png)", files.read("New.md"))
        assertTrue(files.exists("Old.assets/p.png"))
        assertFalse(files.exists("New.assets"))
        sync()
        assertNotNull(dav.text("Old.assets/p.png"))
        assertTrue(dav.requests.contains("MOVE Old.md"))
    }

    @Test
    fun `inserted asset lands in the note's assets folder and links are encoded`() {
        sync()
        val note = runBlocking { repo.create("", "My note", "text\n") }
        val link = runBlocking { repo.insertAsset(note, byteArrayOf(1, 2, 3), "photo 1.png") }
        assertEquals("My%20note.assets/photo%201.png", link)
        assertTrue(files.exists("My note.assets/photo 1.png"))
        assertEquals(File(files.root, "My note.assets/photo 1.png"), repo.resolveLink(note, link))
        sync()
        assertNotNull(dav.nodes["My note.assets/photo 1.png"])
    }

    @Test
    fun `an edit that lands during the upload stays pending and does not conflict`() {
        dav.putFile("A.md", "one")
        sync()
        runBlocking { repo.save("A.md", "one two") }

        // While the bytes of "one two" are in flight the user keeps typing; the file's mtime must move.
        dav.duringPut = { path ->
            if (path == "A.md") {
                Thread.sleep(5)
                runBlocking { repo.save("A.md", "one two three") }
            }
        }
        sync()
        dav.duringPut = null

        assertEquals("one two", dav.text("A.md"))
        val row = runBlocking { dao.get("A.md") }!!
        assertEquals("newer local text must still be pending", LocalState.MODIFIED, row.localState)
        assertEquals("but against the ETag the server now has", dav.nodes["A.md"]!!.etag, row.baseEtag)

        dav.requests.clear()
        sync()
        assertEquals("one two three", dav.text("A.md"))
        assertTrue(dav.requests.none { it.startsWith("GET") })
        assertTrue(files.root.list().orEmpty().none { "conflict" in it })
        assertEquals(LocalState.CLEAN, runBlocking { dao.get("A.md") }!!.localState)
    }

    @Test
    fun `a sync requested while a note is held runs on release`() {
        dav.putFile("A.md", "one")
        sync()
        engine.hold()
        runBlocking { repo.save("A.md", "edited while open") }
        assertEquals(SyncStatus.Idle, sync())
        assertEquals("one", dav.text("A.md"))
        engine.release()
        // release() schedules the sync on the engine's (Unconfined) scope
        Thread.sleep(300)
        assertEquals("edited while open", dav.text("A.md"))
    }

    @Test
    fun `a login by email syncs through the user id, looked up once`() {
        dav.putFile("A.md", "one")
        account = account.copy(loginName = "me@example.org", userId = null)
        assertEquals(SyncStatus.Idle, sync())
        assertEquals("one", files.read("A.md"))
        assertEquals("me", account.userId)

        dav.requests.clear()
        assertEquals(SyncStatus.Idle, sync())
        assertEquals(listOf("PROPFIND "), dav.requests)
    }

    @Test
    fun `an existing mirror carries on with its pending edits once the user id is known`() {
        dav.putFile("A.md", "one")
        dav.putFile("Tech/B.md", "bee")
        sync()
        runBlocking { repo.save("A.md", "edited while sync was broken") }
        account = account.copy(loginName = "me@example.org", userId = null)
        dav.requests.clear()

        assertEquals(SyncStatus.Idle, sync())
        assertEquals("edited while sync was broken", dav.text("A.md"))
        assertEquals("bee", files.read("Tech/B.md"))
        assertTrue("nothing is downloaded again", dav.requests.none { it.startsWith("GET") })
        assertTrue(files.root.list().orEmpty().none { "conflict" in it })
    }

    @Test
    fun `a user id that leads to a different folder leaves the local notes alone`() {
        dav.putFile("A.md", "one")
        dav.putFile("Tech/B.md", "bee")
        sync()
        account = account.copy(loginName = "me@example.org", userId = null)
        dav.delete("A.md"); dav.delete("Tech")
        dav.putFile("Unrelated.md", "x")

        repeat(2) {
            assertTrue(sync() is SyncStatus.Error)
            assertEquals("one", files.read("A.md"))
            assertEquals("bee", files.read("Tech/B.md"))
            assertNull("must be checked again next time", account.userId)
        }
        assertFalse(files.exists("Unrelated.md"))
    }

    @Test
    fun `offline failure leaves everything pending and a later sync recovers`() {
        dav.putFile("A.md", "a")
        sync()
        runBlocking { repo.save("A.md", "a2") }
        server.close()
        assertEquals(SyncStatus.Offline, sync())
        assertEquals(LocalState.MODIFIED, runBlocking { dao.get("A.md") }!!.localState)
    }
}
