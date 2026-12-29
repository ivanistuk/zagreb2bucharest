package layover.app

import android.content.Context
import androidx.core.content.edit
import java.time.Instant
import java.time.LocalDate
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import layover.City
import layover.Query

@Serializable
data class Place(val id: String, val name: String, val country: String, val lat: Double, val lon: Double) {
    fun toCity() = City(id, name, country, lat, lon)

    companion object {
        fun of(city: City) = Place(city.id, city.name, city.country, city.lat, city.lon)
    }
}

/** What the search screen holds. Dates are ISO text, so they can be saved. They always are, because the usual ones are others tomorrow. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class Form(
    val from: Place? = null,
    val to: Place? = null,
    @EncodeDefault val start: String = LocalDate.now().plusDays(14).toString(),
    @EncodeDefault val end: String = LocalDate.now().plusDays(42).toString(),
    val weekendOnly: Boolean = false,
    val minNights: Int = 0,
    val maxNights: Int = 0,
    val maxRideHours: Float = 5f,
    val adults: Int = 1,
    val trains: Boolean = true,
    val avoidNight: Boolean = false,
    val cabinBag: Boolean = false,
) {
    /** "Zagreb → Bucharest" */
    val route: String get() = "${from?.name} → ${to?.name}"
    val startDate: LocalDate get() = LocalDate.parse(start)
    val endDate: LocalDate get() = LocalDate.parse(end)

    /** A search never starts in the past. Once all of its days are over, it moves on and keeps its length. */
    fun fromToday(today: LocalDate = LocalDate.now()): Form = when {
        startDate >= today -> this
        endDate >= today -> copy(start = today.toString())
        else -> copy(start = today.toString(), end = today.plusDays(endDate.toEpochDay() - startDate.toEpochDay()).toString())
    }

    /** Prices from before [pricesSince] are checked again. */
    fun toQuery(settings: Settings, pricesSince: Instant = Instant.MIN): Query? {
        return Query(
            origin = (from ?: return null).toCity(), destination = (to ?: return null).toCity(),
            start = startDate, end = endDate, adults = adults, maxRideHours = maxRideHours.toDouble(),
            minNights = minNights, maxNights = maxNights, weekendOnly = weekendOnly, trains = trains, avoidNight = avoidNight,
            cabinBag = cabinBag, airportMinutes = settings.airportMinutes.toLong(), valuePerHour = settings.hourValue.toDouble(), now = Instant.now(), pricesSince = pricesSince,
        )
    }
}

@Serializable
data class Settings(
    val wizzClub: Boolean = false,
    val hourValue: Float = 10f,
    /** How long to be at an airport before a flight. */
    val airportMinutes: Int = 120,
    val form: Form = Form(),
    val recent: List<Form> = emptyList(),
) {
    /** Places from recent searches to choose as one end: those that were that end come first. The two that are chosen already aren't there. */
    fun known(from: Boolean): List<Place> {
        val (ends, others) = recent.mapNotNull { if (from) it.from else it.to } to recent.mapNotNull { if (from) it.to else it.from }
        return (ends + others).distinctBy { it.id }.filter { it.id != form.from?.id && it.id != form.to?.id }
    }

    fun remember(search: Form) = copy(form = search, recent = (listOf(search) + recent.filter { it.fromToday() != search }).take(6))
}

class Store(context: Context) {
    private val prefs = context.getSharedPreferences("layover", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    fun load(): Settings {
        val saved = prefs.getString(KEY, null) ?: return Settings()
        return try {
            json.decodeFromString<Settings>(saved).let { it.copy(form = it.form.fromToday()) }
        } catch (_: SerializationException) {
            Settings()
        }
    }

    fun save(settings: Settings) = prefs.edit { putString(KEY, json.encodeToString(settings)) }

    /** Kept apart from the settings, so that neither is lost if the other can't be read. */
    fun loadTrips(): List<SavedTrip> = try {
        prefs.getString(TRIPS, null)?.let { json.decodeFromString<List<SavedTrip>>(it) }.orEmpty()
    } catch (_: SerializationException) {
        emptyList()
    }

    fun saveTrips(trips: List<SavedTrip>) = prefs.edit { putString(TRIPS, json.encodeToString(trips)) }

    fun loadSearches(): List<SeenSearch> = try {
        prefs.getString(SEARCHES, null)?.let { json.decodeFromString<List<SeenSearch>>(it) }.orEmpty()
    } catch (_: SerializationException) {
        emptyList()
    }

    fun loadRounds(): Rounds = try {
        prefs.getString(ROUNDS, null)?.let { json.decodeFromString<Rounds>(it) } ?: Rounds()
    } catch (_: SerializationException) {
        Rounds()
    }

    fun saveRounds(rounds: Rounds) = prefs.edit { putString(ROUNDS, json.encodeToString(rounds)) }

    fun saveSearches(searches: List<SeenSearch>) = prefs.edit { putString(SEARCHES, json.encodeToString(searches)) }

    private companion object {
        const val KEY = "settings"
        const val TRIPS = "trips"
        const val SEARCHES = "searches"
        const val ROUNDS = "rounds"
    }
}
