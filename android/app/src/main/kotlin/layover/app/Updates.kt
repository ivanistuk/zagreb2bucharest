package layover.app

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import java.io.File
import java.io.IOException
import java.net.UnknownHostException
import java.security.MessageDigest
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import layover.Http
import layover.OfflineException
import layover.SourceException
import okhttp3.OkHttpClient
import okhttp3.Request

/** A version of the app on GitHub. Its [notes] say what's new, and [sha256] tells whether the file at [url] arrived whole. */
data class Release(val version: String, val notes: String, val url: String, val size: Long, val sha256: String?)

/** Looks for newer versions of the app in the [repository] on GitHub and gets them. Only for the main thread. */
class Updates(private val app: Context, private val http: Http, private val repository: String?) {
    private val folder = File(app.cacheDir, "updates")
    private val client by lazy { OkHttpClient() }

    /** The latest version, if it's newer than this one. */
    var release by mutableStateOf<Release?>(null)
        private set

    /** How much of it has arrived, from 0 to 1, or null if it isn't on its way. */
    var progress by mutableStateOf<Float?>(null)
        private set

    /** Why it couldn't be installed the last time. */
    var problem by mutableStateOf<String?>(null)
        private set

    suspend fun check() {
        if (repository == null || progress != null) return
        val latest = try {
            http.get("https://api.github.com/repos/$repository/releases/latest", emptyMap(), keep = 10.minutes, agent = AGENT, parse = ::releaseOf)
        } catch (_: SourceException) {
            return // There's a next time.
        }
        if (progress != null) return
        release = latest?.takeIf { isNewer(it.version, BuildConfig.VERSION_NAME) }
        if (release == null) withContext(Dispatchers.IO) { folder.deleteRecursively() } // what this version came from
    }

    /** Downloads the [release] and hands it to Android, which asks you before it installs anything. */
    suspend fun install() {
        val release = release ?: return
        if (progress != null) return
        progress = 0f
        problem = null
        try {
            val file = File(folder, "ZaBu-${release.version}.apk")
            withContext(Dispatchers.IO) {
                if (!file.exists()) {
                    folder.deleteRecursively()
                    client.download(release, file) { progress = it }
                }
                if (!isUpdate(file)) {
                    folder.deleteRecursively()
                    throw SourceException("The file on GitHub isn't a newer ZaBu")
                }
            }
            app.startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(FileProvider.getUriForFile(app, "${app.packageName}.files", file), "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (e: SourceException) {
            problem = e.advice()
        } catch (_: ActivityNotFoundException) {
            problem = "This phone doesn't let apps install others."
        } finally {
            progress = null
        }
    }

    /** Android itself makes sure that it's from the same author. */
    private fun isUpdate(file: File): Boolean {
        val new = app.packageManager.getPackageArchiveInfo(file.path, 0) ?: return false
        return new.packageName == app.packageName && PackageInfoCompat.getLongVersionCode(new) > BuildConfig.VERSION_CODE
    }
}

private const val AGENT = "ZaBu/${BuildConfig.VERSION_NAME}"

/** "someone/project", if this is the [address] of a repository on GitHub. */
fun repositoryAt(address: String): String? = Regex("https://github\\.com/([\\w.-]+/[\\w.-]+?)(\\.git)?/?").matchEntire(address)?.groupValues?.get(1)

/** Whether 1.10 is newer than 1.9, for example. What isn't made of numbers never is. */
fun isNewer(version: String, than: String): Boolean {
    val (new, old) = listOf(version, than).map { text -> text.split('.').map { it.toIntOrNull() ?: return false } }
    val length = maxOf(new.size, old.size)
    return (0..<length).map { new.getOrElse(it) { 0 }.compareTo(old.getOrElse(it) { 0 }) }.find { it != 0 } == 1
}

/** Reads what GitHub says about a release. Null if there's no app in it. */
fun releaseOf(json: String): Release? {
    val release = JSON.decodeFromString<GitHubRelease>(json)
    val app = release.assets.find { it.name.endsWith(".apk") } ?: return null
    return Release(release.tag.removePrefix("v"), release.body.orEmpty().replace("\r", "").trim(), app.url, app.size, app.digest?.takeIf { it.startsWith(SHA256) }?.removePrefix(SHA256))
}

private val JSON = Json { ignoreUnknownKeys = true }
private const val SHA256 = "sha256:"

@Serializable
private class GitHubRelease(@SerialName("tag_name") val tag: String, val body: String? = null, val assets: List<Asset> = emptyList()) {
    @Serializable
    class Asset(val name: String, val size: Long, @SerialName("browser_download_url") val url: String, val digest: String? = null)
}

/** Saves the app of a [release] as [file]. That's only there once all of it has arrived. */
suspend fun OkHttpClient.download(release: Release, file: File, onProgress: (Float) -> Unit) = runInterruptible(Dispatchers.IO) {
    val part = File("${file.path}.part")
    val hash = MessageDigest.getInstance("SHA-256")
    try {
        file.parentFile?.mkdirs()
        newCall(Request.Builder().url(release.url).header("User-Agent", AGENT).build()).execute().use { response ->
            if (!response.isSuccessful) throw SourceException("GitHub refused the download (${response.code})")
            val from = response.body.byteStream()
            part.outputStream().use { to ->
                val buffer = ByteArray(1 shl 16)
                var arrived = 0L
                while (true) {
                    val count = from.read(buffer)
                    if (count < 0) break
                    to.write(buffer, 0, count)
                    hash.update(buffer, 0, count)
                    arrived += count
                    onProgress((arrived.toFloat() / release.size).coerceAtMost(1f))
                }
            }
        }
        if (release.sha256 != null && hash.digest().joinToString("") { "%02x".format(it) } != release.sha256) throw SourceException("The download was damaged")
        if (!part.renameTo(file)) throw IOException()
    } catch (_: UnknownHostException) {
        throw OfflineException()
    } catch (_: IOException) {
        throw SourceException("The download didn't work")
    } finally {
        part.delete()
    }
}
