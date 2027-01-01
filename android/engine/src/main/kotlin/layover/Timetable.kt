package layover

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.Month
import java.time.temporal.TemporalAdjusters

/**
 * The day whose trains show best how they'll run on this one. Up to the [last] day with a timetable, that's the day itself. After it,
 * it's the same weekday in the last week that has one. In March 2027, 335 of 340 trains on five French routes ran the same way a week to
 * three months later. Null if the yearly timetable changes in between, as hardly any train is sure to stay the same then.
 */
internal fun LocalDate.trainsLike(last: LocalDate): LocalDate? {
    if (this <= last) return this
    val weekday = if (isHoliday) DayOfWeek.SUNDAY else dayOfWeek
    return generateSequence(last.with(TemporalAdjusters.previousOrSame(weekday))) { it.minusWeeks(1) }.first { !it.isHoliday }
        .takeIf { it.timetable == timetable }
}

/** The first day of the timetable that trains all over Europe run by on this day. A new one starts after the second Saturday of December. */
internal val LocalDate.timetable: LocalDate
    get() {
        fun start(year: Int) = LocalDate.of(year, Month.DECEMBER, 1).with(TemporalAdjusters.dayOfWeekInMonth(2, DayOfWeek.SATURDAY)).plusDays(1)
        return start(year).takeIf { this >= it } ?: start(year - 1)
    }

/** The holidays that most countries share, when trains run as on Sundays. */
private val LocalDate.isHoliday: Boolean
    get() = (month to dayOfMonth) in HOLIDAYS || this == easter(year).plusDays(1)

private val HOLIDAYS = setOf(Month.JANUARY to 1, Month.MAY to 1, Month.DECEMBER to 25, Month.DECEMBER to 26)

/** This day, or if fewer trains may run because it's a holiday somewhere, the last one before it that isn't. */
internal fun LocalDate.orBeforeHoliday(): LocalDate = generateSequence(this) { it.minusDays(1) }.first { !it.isHoliday && (it.month to it.dayOfMonth) !in HOLIDAYS_OF_SOME }

private val HOLIDAYS_OF_SOME = setOf(Month.JANUARY to 6, Month.AUGUST to 15, Month.NOVEMBER to 1, Month.DECEMBER to 8)

/** Easter Sunday, by the method of Meeus, Jones and Butcher. */
internal fun easter(year: Int): LocalDate {
    val a = year % 19
    val b = year / 100
    val c = year % 100
    val h = (19 * a + b - b / 4 - (b - (b + 8) / 25 + 1) / 3 + 15) % 30
    val l = (32 + 2 * (b % 4) + 2 * (c / 4) - h - c % 4) % 7
    val m = (a + 11 * h + 22 * l) / 451
    val day = h + l - 7 * m + 114
    return LocalDate.of(year, day / 31, day % 31 + 1)
}
