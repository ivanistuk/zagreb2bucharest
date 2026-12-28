package layover

import java.io.File
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

/**
 * Searches the real sites. Run with LIVE=1 to check that they still answer as expected.
 * CACHE=<folder> keeps the answers, to search again without asking the sites.
 * Add CONTACT=<your site or repository> to include trains: Transitous wants to know who is asking.
 */
@EnabledIfEnvironmentVariable(named = "LIVE", matches = "1")
class LiveTest {
    @Test
    fun `finds Zagreb to Bucharest via Budapest`() = runBlocking {
        val began = System.currentTimeMillis()
        val requests = ConcurrentLinkedQueue<Triple<String, Long, Long>>()
        val client = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val start = System.currentTimeMillis()
            chain.proceed(chain.request()).also { answer ->
                val url = chain.request().url
                requests += Triple("${url.host}/${url.pathSegments.last()} ${answer.code}", start - began, System.currentTimeMillis() - start)
            }
        }).build()
        val cache = System.getenv("CACHE")?.let(::File) ?: Files.createTempDirectory("layover").toFile().also { it.deleteOnExit() }
        val http = Http(DiskCache(cache), client)
        val flixbus = FlixBus(http)
        val start = LocalDate.now().plusDays(40)
        val trains = System.getenv("CONTACT")?.let { Transitous(http, "layover-test/1.1 (+$it)") }
        val q = Query(flixbus.findCities("Zagreb").first(), flixbus.findCities("Bucharest").first(), start, start.plusDays(27),
            maxRideHours = System.getenv("HOURS")?.toDouble() ?: 5.0, maxNights = 1)
        val result = Planner(flixbus, Kiwi(http), Ryanair(http), trains).search(
            q, { println("${System.currentTimeMillis() - began} ms $it") }, { found, next -> println("${System.currentTimeMillis() - began} ms, ${found.trips.size} trips before $next") })
        println("${System.currentTimeMillis() - began} ms, ${result.trips.size} trips, notes ${result.notes}")
        for ((nights, trips) in Options(result.trips, 10.0, wizzClub = false).ranked(all = false)) for (t in trips) {
            println("$nights nights, €%.2f, %s, %s: %s".format(t.price(false), t.travelTime, t.depart, t.legs.joinToString(" | ") {
                "${it.mode} ${it.from}-${it.to} ${it.depart.toLocalTime()}-${it.arrive.toLocalTime()} ${it.carrier} ${it.fare}" }))
        }
        for ((name, all) in requests.groupBy { it.first }) {
            println("${all.size} x $name, from ${all.minOf { it.second }} to ${all.maxOf { it.second + it.third }} ms, slowest ${all.maxOf { it.third }} ms, average ${all.map { it.third }.average().toInt()} ms")
        }
        val rechecker = Rechecker(flixbus, Kiwi(http), Ryanair(http))
        for (trip in Options(result.trips, 10.0, wizzClub = false).ranked(all = false).values.map { it.first() }) {
            val again = rechecker.check(trip, cabinBag = false, Instant.now())
            println("checked again: €%.2f, now €%.2f, missing: %s".format(trip.price(false), again.trip.price(false), again.missing))
            assertNull(again.missing)
        }
        println("memory: at most ${ManagementFactory.getMemoryPoolMXBeans().filter { it.type.name == "HEAP" }.sumOf { it.peakUsage.used } / 1_000_000} MB")
        println("by train: " + result.trips.filter { it.byTrain }.groupingBy { "${it.via} ${it.legs.first { l -> l.mode == Mode.TRAIN }.number}" }.eachCount())
        assertTrue(result.trips.any { it.via == "Budapest" })
        assertTrue(result.notes.isEmpty())
        assertTrue(trains == null || result.trips.any { it.byTrain })
    }
}
