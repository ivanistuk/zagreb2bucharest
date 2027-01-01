package layover

import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class TimetableTest {
    private fun like(day: String, last: String) = LocalDate.parse(day).trainsLike(LocalDate.parse(last))?.toString()

    @Test
    fun `after the last timetable, trains run like on the same weekday before`() {
        assertEquals(listOf("2027-03-19", "2027-03-20"), listOf("2027-03-19", "2027-03-20").map { like(it, last = "2027-03-20") })
        assertEquals("2027-03-14", like("2027-03-21", last = "2027-03-20"))
        assertEquals("2027-03-17", like("2027-04-07", last = "2027-03-20"))
        assertEquals("2027-03-20", like("2027-04-10", last = "2027-03-20"))
    }

    @Test
    fun `a holiday is like a Sunday and no example for others`() {
        assertEquals("2027-03-14", like("2027-03-29", last = "2027-03-20")) // Easter Monday
        assertEquals("2027-03-22", like("2027-04-05", last = "2027-04-01"))
        assertEquals("2027-04-24", like("2027-05-08", last = "2027-05-05")) // 1 May is a Saturday
        assertEquals("2026-12-18", like("2027-01-08", last = "2027-01-05")) // both Christmas and New Year's Day are Fridays
        assertEquals(listOf("2026-04-05", "2027-03-28", "2028-04-16", "2038-04-25"), listOf(2026, 2027, 2028, 2038).map { easter(it).toString() })
    }

    @Test
    fun `the day before a holiday stands for it`() {
        val days = listOf("2027-01-05", "2027-01-06", "2027-12-08", "2027-12-26", "2030-01-01")
        assertEquals(listOf("2027-01-05", "2027-01-05", "2027-12-07", "2027-12-24", "2029-12-31"), days.map { LocalDate.parse(it).orBeforeHoliday().toString() })
    }

    @Test
    fun `nothing tells how trains run after the timetable changes in December`() {
        assertEquals("2027-03-20", like("2027-12-11", last = "2027-03-20"))
        assertEquals(null, like("2027-12-12", last = "2027-03-20"))
        assertEquals(null, like("2027-12-17", last = "2027-12-14")) // the Friday before that has the old one
        assertEquals("2027-12-13", like("2027-12-20", last = "2027-12-14"))
        assertEquals("2027-12-19", like("2028-01-01", last = "2027-12-20"))
    }
}
