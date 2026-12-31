package layover.app

import java.io.File
import java.net.UnknownHostException
import java.security.MessageDigest
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import layover.OfflineException
import layover.SourceException
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

class UpdatesTest {
    private val folder = createTempDirectory().toFile()
    private val file = File(folder, "updates/ZaBu-1.41.apk")
    private val app = ByteArray(200_000) { it.toByte() }
    private val release = Release("1.41", "", "https://github.com/a/b/releases/download/v1.41/ZaBu-1.41.apk", 200_000, null)

    @AfterTest
    fun tidy() {
        folder.deleteRecursively()
    }

    /** Always answers the same instead of GitHub. */
    private fun github(body: ByteArray, code: Int = 200) = OkHttpClient.Builder().addInterceptor {
        Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1).code(code).message("").body(body.toResponseBody()).build()
    }.build()

    @Test
    fun `versions are compared number by number`() {
        for ((new, old) in listOf("1.41" to "1.40", "1.10" to "1.9", "2.0" to "1.41", "1.41.1" to "1.41", "1.41" to "1.40.3")) {
            assertTrue(isNewer(new, old), "$new after $old")
            assertFalse(isNewer(old, new), "$old after $new")
        }
        assertFalse(isNewer("1.41", "1.41"))
        assertFalse(isNewer("1.41.0", "1.41"))
        assertFalse(isNewer("nightly", "1.41"))
        assertFalse(isNewer("../1.42", "1.41"))
    }

    @Test
    fun `only a repository on GitHub has releases`() {
        for (address in listOf("https://github.com/ann/zabu", "https://github.com/ann/zabu/", "https://github.com/ann/zabu.git")) assertEquals("ann/zabu", repositoryAt(address))
        for (address in listOf("", "https://github.com/ann", "https://example.org/ann/zabu", "https://github.com/ann/zabu/issues")) assertNull(repositoryAt(address))
    }

    @Test
    fun `a release has a version, what's new and the app`() {
        fun json(assets: String, body: String = "\"- Faster\\r\\n- Better\\r\\n\"") = """{"url": "x", "tag_name": "v1.41", "body": $body, "assets": [$assets]}"""
        val notes = """{"name": "notes.txt", "size": 5, "browser_download_url": "https://github.com/n", "digest": null}"""
        val apk = """{"name": "ZaBu-1.41.apk", "size": 2100000, "browser_download_url": "https://github.com/z", "digest": "sha256:ab12"}"""
        assertEquals(Release("1.41", "- Faster\n- Better", "https://github.com/z", 2_100_000, "ab12"), releaseOf(json("$notes, $apk")))
        assertEquals(Release("1.41", "", "https://github.com/z", 2_100_000, null), releaseOf(json(apk.replace("\"sha256:ab12\"", "null"), body = "null")))
        assertNull(releaseOf(json(notes)))
    }

    @Test
    fun `the app is there once all of it has arrived`() = runBlocking {
        val steps = mutableListOf<Float>()
        github(app).download(release, file) { steps += it }
        assertContentEquals(app, file.readBytes())
        assertEquals(1f, steps.last())
        assertEquals(steps.sorted(), steps)
        assertEquals(listOf(file.name), file.parentFile.list()!!.toList())
    }

    @Test
    fun `a file that isn't the one on GitHub is thrown away`() = runBlocking {
        val sha256 = MessageDigest.getInstance("SHA-256").digest(app).joinToString("") { "%02x".format(it) }
        github(app).download(release.copy(sha256 = sha256), file) {}
        assertTrue(file.delete())
        val problem = assertFailsWith<SourceException> { github(app.copyOf(150_000)).download(release.copy(sha256 = sha256), file) {} }
        assertEquals("The download was damaged. Try again in a minute.", problem.advice())
        assertEquals(emptyList(), file.parentFile.list()!!.toList())
    }

    @Test
    fun `it says why there's no download`() = runBlocking {
        val refused = assertFailsWith<SourceException> { github(ByteArray(0), 404).download(release, file) {} }
        assertEquals("GitHub refused the download (404). Try again in a minute.", refused.advice())
        val offline = OkHttpClient.Builder().addInterceptor { throw UnknownHostException() }.build()
        assertFailsWith<OfflineException> { offline.download(release, file) {} }
        assertFalse(file.exists())
    }
}
