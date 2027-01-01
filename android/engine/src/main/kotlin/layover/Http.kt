package layover

import java.io.File
import java.io.IOException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** A data source refused or failed a request. */
open class SourceException(message: String) : Exception(message)

/** The site turned the request down. Its [answer] may say why. */
class RefusedException(message: String, val answer: String) : SourceException(message)

/** Worth another try after a pause, up to [tries] in all. */
open class TemporaryException(message: String, val tries: Int = 4) : SourceException(message)

/** The phone can't even look up the site's address, so waiting longer won't help. */
class OfflineException : TemporaryException("no internet connection", tries = 2)

/** How long a price is good enough to show again. Whatever is kept for longer isn't a price that the app shows. */
val PRICES = 6.hours

/**
 * When the prices of one search were checked. Travels in the coroutine context, so the sources needn't know about it.
 * Prices from before [since] are asked for again.
 */
internal class PriceCheck(val since: Instant) : AbstractCoroutineContextElement(PriceCheck) {
    private val seen = AtomicReference<ClosedRange<Instant>?>()

    /** From the oldest price to the newest, or null without any. */
    val times: ClosedRange<Instant>? get() = seen.get()

    /** Sites whose address can't be looked up, so asking them once is enough. */
    val unreachable: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Whether some prices are from before [since], because the site didn't answer this time. */
    @Volatile var incomplete = false

    fun add(at: Instant) {
        seen.updateAndGet { if (it == null) at..at else minOf(it.start, at)..maxOf(it.endInclusive, at) }
    }

    companion object Key : CoroutineContext.Key<PriceCheck>
}

/** What a site sent, and when. */
class Answer(val text: String, val at: Instant)

/** Remembers answers in a folder, or only in memory without one. Safe to delete at any time. */
class DiskCache(private val folder: File?, private val now: () -> Long = System::currentTimeMillis) {
    private val memory = ConcurrentHashMap<String, Pair<Long, String>>()

    /** [keep] has to be the same as when it was put here. */
    fun get(key: String, keep: Duration): Answer? {
        val (expires, text) = (if (folder == null) memory[key] else read(key)) ?: return null
        return Answer(text, Instant.ofEpochMilli(expires - keep.inWholeMilliseconds)).takeIf { expires > now() }
    }

    fun put(key: String, value: String, keep: Duration): Answer {
        val time = now()
        val expires = time + keep.inWholeMilliseconds
        val answer = Answer(value, Instant.ofEpochMilli(time))
        if (folder == null) {
            memory[key] = expires to value
            return answer
        }
        try {
            folder.mkdirs()
            val part = File.createTempFile("part", null, folder)
            GZIPOutputStream(part.outputStream()).bufferedWriter().use { it.write("$expires\n$value") }
            part.renameTo(file(key))
        } catch (_: IOException) {
            // A full disk only means asking again next time.
        }
        return answer
    }

    /** Removes answers that are out of date. */
    fun prune() {
        folder?.listFiles()?.forEach { f ->
            val expires = runCatching { unpack(f).use { it.readLine().toLong() } }.getOrDefault(0)
            if (expires < now()) f.delete()
        }
    }

    private fun read(key: String): Pair<Long, String>? = try {
        val text = file(key).takeIf { it.exists() }?.let { f -> unpack(f).use { it.readText() } }
        text?.let { it.substringBefore('\n').toLong() to it.substringAfter('\n') }
    } catch (_: IOException) {
        null
    } catch (_: NumberFormatException) {
        null
    }

    private fun unpack(file: File) = GZIPInputStream(file.inputStream()).bufferedReader()

    private fun file(key: String): File {
        val hash = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
        return File(folder, hash.joinToString("") { "%02x".format(it) }.take(40))
    }
}

/** Cached requests that stay gentle on sites we have no contract with. */
class Http(
    private val cache: DiskCache,
    // Transitous may need more than the usual ten seconds to look at a hundred cities.
    private val client: OkHttpClient = OkHttpClient.Builder().readTimeout(20, TimeUnit.SECONDS).build(),
    private val parallelPerHost: Int = 3,
    private val pause: Duration = 1.5.seconds,
) {
    private val slots = ConcurrentHashMap<String, Semaphore>()

    /** Requests that are on their way, by what they ask for. */
    private val underway = ConcurrentHashMap<String, Deferred<Answer>>()

    /** [parse] also decides whether an answer is good enough to remember. */
    suspend fun <T> get(url: String, params: Map<String, String>, keep: Duration, agent: String = USER_AGENT, parse: (String) -> T): T {
        val full = url.toHttpUrl().newBuilder().apply { params.forEach { (k, v) -> addQueryParameter(k, v) } }.build()
        return cached("GET $full", full, null, keep, agent, parse)
    }

    suspend fun <T> post(url: String, json: String, keep: Duration, parse: (String) -> T): T =
        cached("POST $url $json", url.toHttpUrl(), json, keep, USER_AGENT, parse)

    /** Whoever asks for something that is already on its way waits for that answer instead of asking again. */
    private suspend fun <T> cached(key: String, url: HttpUrl, json: String?, keep: Duration, agent: String, parse: (String) -> T): T {
        val check = currentCoroutineContext()[PriceCheck]?.takeIf { keep <= PRICES }
        while (true) {
            val mine = CompletableDeferred<Answer>()
            val other = underway.putIfAbsent(key, mine)
            if (other == null) {
                val answer = runCatching { ask(key, url, json, keep, agent, check, parse) }
                underway.remove(key)
                answer.onSuccess { mine.complete(it.first) }.onFailure { mine.completeExceptionally(it) }
                return answer.getOrThrow().also { check?.add(it.first.at) }.second
            }
            val answer = try {
                other.await()
            } catch (_: CancellationException) {
                currentCoroutineContext().ensureActive()
                continue // only the search that asked first was stopped
            }
            check?.add(answer.at)
            return read(url, answer.text, parse)
        }
    }

    /** The answer as it was sent, and what [parse] makes of it. */
    private suspend fun <T> ask(key: String, url: HttpUrl, json: String?, keep: Duration, agent: String, check: PriceCheck?, parse: (String) -> T): Pair<Answer, T> {
        val old = cache.get(key, keep)
        if (old != null && (check == null || url.host in check.unreachable || old.at >= check.since)) return old to read(url, old.text, parse)
        return try {
            askAnew(key, url, json, keep, agent, parse)
        } catch (e: SourceException) {
            // An older price is better than none.
            if (old == null) throw e
            check?.incomplete = true
            if (e is OfflineException) check?.unreachable?.add(url.host)
            old to read(url, old.text, parse)
        }
    }

    private suspend fun <T> askAnew(key: String, url: HttpUrl, json: String?, keep: Duration, agent: String, parse: (String) -> T): Pair<Answer, T> {
        var attempt = 1
        while (true) {
            try {
                val text = send(url, json, agent)
                val read = read(url, text, parse)
                return cache.put(key, text, keep) to read
            } catch (e: TemporaryException) {
                if (attempt >= e.tries) throw e
            }
            delay((pause.inWholeMilliseconds * attempt * attempt).milliseconds)
            attempt++
        }
    }

    private fun <T> read(url: HttpUrl, text: String, parse: (String) -> T): T = try {
        parse(text)
    } catch (e: CancellationException) {
        throw e
    } catch (e: SourceException) {
        throw e
    } catch (_: Exception) {
        throw SourceException("${url.host} sent an answer the app doesn't understand")
    }

    private suspend fun send(url: HttpUrl, json: String?, agent: String): String {
        val request = Request.Builder().url(url)
            .header("User-Agent", agent)
            .header("Accept", "application/json, text/event-stream")
            .apply { if (json != null) post(json.toRequestBody("application/json".toMediaType())) }
            .build()
        return slots.getOrPut(url.host) { Semaphore(parallelPerHost) }.withPermit {
            try {
                runInterruptible(Dispatchers.IO) {
                    client.newCall(request).execute().use { response ->
                        val code = response.code
                        when {
                            response.isSuccessful -> response.body.string()
                            code == 429 || code >= 500 -> throw TemporaryException("${url.host} is busy ($code)")
                            else -> throw RefusedException("${url.host} refused the request ($code)", response.body.string())
                        }
                    }
                }
            } catch (_: UnknownHostException) {
                throw OfflineException()
            } catch (_: IOException) {
                throw TemporaryException("${url.host} can't be reached", tries = 2)
            }
        }
    }

    private companion object {
        const val USER_AGENT = "layover-app/1.0"
    }
}
