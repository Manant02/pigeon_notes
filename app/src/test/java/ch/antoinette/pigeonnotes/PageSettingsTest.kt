package ch.antoinette.pigeonnotes

import ch.antoinette.pigeonnotes.data.local.Account
import ch.antoinette.pigeonnotes.data.local.AccountSource
import ch.antoinette.pigeonnotes.data.local.FileStore
import ch.antoinette.pigeonnotes.data.local.db.LocalState
import ch.antoinette.pigeonnotes.data.sync.SyncEngine
import ch.antoinette.pigeonnotes.domain.NotesRepository
import ch.antoinette.pigeonnotes.domain.OldPagePrefs
import ch.antoinette.pigeonnotes.domain.PagePrefs
import ch.antoinette.pigeonnotes.domain.PageSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PageSettingsTest {
    private class Old(prefs: PagePrefs?) : OldPagePrefs {
        override val oldPagePrefs = MutableStateFlow(prefs)
        override suspend fun forgetOldPagePrefs() { oldPagePrefs.value = null }
    }

    private lateinit var dir: File
    private lateinit var files: FileStore
    private lateinit var repo: NotesRepository
    private val dao = FakeSyncDao()

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("pigeon").toFile()
        files = FileStore(File(dir, "notes"))
        val nobody = object : AccountSource {
            override suspend fun currentAccount(): Account? = null
            override suspend fun markSynced(at: Long) = Unit
            override suspend fun saveUserId(account: Account, userId: String) = Unit
        }
        repo = NotesRepository(files, dao, SyncEngine(nobody, dao, files, OkHttpClient(), CoroutineScope(Dispatchers.Unconfined)))
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun settings(old: OldPagePrefs = Old(null)) = PageSettings(files, dao, repo, old)

    @Test
    fun `reads the file of the desktop app and keeps what it does not know`() = runBlocking {
        repo.save(
            PagePrefs.FILE,
            """{"version":3,"theme":"x","pages":{"order":["Pages/B"],"colors":{"Pages/A":"TEAL","Pages/B":"MAUVE"},"icons":{"Pages/A":"cat"}}}""",
        )
        val s = settings()
        assertEquals(listOf("Pages/B"), s.pageOrder.first())
        assertEquals(PageSettings.DEFAULT_PAGE_ROWS, s.pageRows.first())
        s.setPageColor("Pages/C", "RED")
        s.setPageRows(3)
        assertEquals(mapOf("Pages/A" to "TEAL", "Pages/B" to "MAUVE", "Pages/C" to "RED"), s.pageColors.first())
        val all = JSONObject(files.read(PagePrefs.FILE))
        assertEquals("x", all.getString("theme"))
        assertEquals(3, all.getInt("version"))
        assertEquals("cat", all.getJSONObject("pages").getJSONObject("icons").getString("Pages/A"))
        assertEquals(3, all.getJSONObject("pages").getInt("rows"))
    }

    @Test
    fun `a renamed page keeps its colour and place and a deleted one loses them`() = runBlocking {
        val s = settings()
        s.setPageOrder(listOf("a", "b"))
        s.setPageColor("a", "PINK")
        s.renamePageRefs("a", "c")
        assertEquals(listOf("c", "b"), s.pageOrder.first())
        assertEquals(mapOf("c" to "PINK"), s.pageColors.first())
        s.renamePageRefs("c", null)
        assertEquals(listOf("b"), s.pageOrder.first())
        assertEquals(emptyMap<String, String>(), s.pageColors.first())
        s.setPageColor("b", "RED")
        s.setPageColor("b", "DEFAULT")
        assertEquals(emptyMap<String, String>(), s.pageColors.first())
    }

    @Test
    fun `settings kept on the phone count at once and move into the file`() = runBlocking {
        val old = Old(PagePrefs(listOf("Pages/B", "Pages/A"), mapOf("Pages/A" to "TEAL", "Pages/B" to "DEFAULT"), 3))
        val s = settings(old)
        assertEquals(3, s.pageRows.first())
        assertEquals(mapOf("Pages/A" to "TEAL"), s.pageColors.first())
        assertFalse(files.exists(PagePrefs.FILE))

        s.adoptOld()
        assertNull(old.oldPagePrefs.value)
        assertEquals(PagePrefs(listOf("Pages/B", "Pages/A"), mapOf("Pages/A" to "TEAL"), 3), PagePrefs.parse(files.read(PagePrefs.FILE)))
        assertEquals(LocalState.NEW, dao.get(PagePrefs.FILE)!!.localState)
    }

    @Test
    fun `what the desktop app chose wins over what the phone kept`() = runBlocking {
        repo.save(PagePrefs.FILE, """{"pages":{"colors":{"Pages/A":"RED"}}}""")
        val s = settings(Old(PagePrefs(listOf("Pages/B"), mapOf("Pages/A" to "TEAL", "Pages/B" to "BLUE"), 1)))
        s.adoptOld()
        assertEquals(mapOf("Pages/A" to "RED", "Pages/B" to "BLUE"), s.pageColors.first())
        assertEquals(listOf("Pages/B"), s.pageOrder.first())
        assertEquals(1, s.pageRows.first())
    }

    @Test
    fun `a file that cannot be understood is not overwritten`() = runBlocking {
        repo.save(PagePrefs.FILE, "{ half a file")
        val old = Old(PagePrefs(rows = 3))
        val s = settings(old)
        s.setPageColor("Pages/A", "RED")
        s.adoptOld()
        assertEquals("{ half a file", files.read(PagePrefs.FILE))
        assertEquals(3, s.pageRows.first())
        assertEquals(PagePrefs(rows = 3), old.oldPagePrefs.value)
    }
}
