package layover

import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZonedDateTime
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/** Saves a time as ISO text, which [parse] reads again. */
sealed class AsText<T : Any>(name: String, private val parse: (String) -> T) : KSerializer<T> {
    override val descriptor = PrimitiveSerialDescriptor("layover.$name", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: T) = encoder.encodeString(value.toString())

    override fun deserialize(decoder: Decoder): T = try {
        parse(decoder.decodeString())
    } catch (e: DateTimeException) {
        throw SerializationException(e.message, e)
    }
}

object InstantText : AsText<Instant>("Instant", Instant::parse)
object LocalDateText : AsText<LocalDate>("LocalDate", LocalDate::parse)
object ZonedDateTimeText : AsText<ZonedDateTime>("ZonedDateTime", ZonedDateTime::parse)
object DurationText : AsText<Duration>("Duration", Duration::parse)
