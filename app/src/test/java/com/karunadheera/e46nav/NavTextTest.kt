package com.karunadheera.e46nav

import org.junit.Assert.assertEquals
import org.junit.Test

class NavTextTest {
    private fun check(expected: NavText.Parts, title: String, text: String, sub: String = "") =
        assertEquals(expected, NavText.split(title, text, sub))

    @Test
    fun distanceAndInstructionInOneLine() = check(
        NavText.Parts("170 m", "Turn right onto Parkland Dr", "Arrive 12:25"),
        "170 m Turn right onto Parkland Dr", "Arrive 12:25",
    )

    @Test
    fun noSpaceBeforeUnit() = check(
        NavText.Parts("170m", "Turn right onto Parkland Dr", "Arrive 12:25"),
        "170m Turn right onto Parkland Dr", "Arrive 12:25",
    )

    @Test
    fun distanceOnItsOwnLine() = check(
        NavText.Parts("170 m", "Turn right onto Parkland Dr", ""),
        "170 m", "Turn right onto Parkland Dr",
    )

    @Test
    fun distanceSecond() = check(
        NavText.Parts("0.2 mi", "Turn right onto Parkland Dr", ""),
        "Turn right onto Parkland Dr", "0.2 mi",
    )

    @Test
    fun separatorAndSubText() = check(
        NavText.Parts("300 m", "Turn left", "12 min - 5.1 km - 14:32"),
        "300 m - Turn left", "", "12 min - 5.1 km - 14:32",
    )

    @Test
    fun noDistanceYet() = check(
        NavText.Parts("", "Head towards Parkland Dr", "Arrive 12:25"),
        "Head towards Parkland Dr", "Arrive 12:25",
    )

    @Test
    fun distanceAtTheEnd() = check(
        NavText.Parts("1.2 km", "Continue onto M1", ""),
        "Continue onto M1 for 1.2 km", "",
    )

    @Test
    fun streetStartingWithDigitsIsNotADistance() = check(
        NavText.Parts("50 m", "Turn left onto 5 Mile Rd", ""),
        "50 m", "Turn left onto 5 Mile Rd",
    )

    private val brisbane = java.time.ZoneId.of("Australia/Brisbane")
    private fun at(h: Int, m: Int) = java.time.ZonedDateTime.of(2026, 12, 15, h, m, 0, 0, brisbane)

    @Test
    fun timeAndDistanceLeft() {
        // Your Maps screen at 11:52: 2 hr 5 min, 162 km, arriving 13:57.
        assertEquals(
            "Arrive 13:57 - 2 hr 5 min - 162 km",
            NavText.withTimeAndDistanceLeft("Arrive 13:57", at(11, 52), false, 162_300, false),
        )
        assertEquals("Arrive 12:25 - 23 min", NavText.withTimeAndDistanceLeft("Arrive 12:25", at(12, 2), false, null, false))
        // Already there: left alone.
        assertEquals(
            "12 min - 5.1 km - 14:32",
            NavText.withTimeAndDistanceLeft("12 min - 5.1 km - 14:32", at(14, 20), false, 5100, false),
        )
    }

    @Test
    fun arrivalInAnotherTimeZone() {
        // Your log: 12:13 in Brisbane, "Arrive 02:10 AEDT" (Sydney, daylight saving) - 12 hr 57 min.
        assertEquals(12 * 60 + 57, NavText.minutesUntil("Arrive 02:10 AEDT", at(12, 13), false))
        assertEquals(12 * 60 + 57, NavText.minutesUntil("Arrive 02:10 AEDT", at(12, 13), true))
        assertEquals(60, NavText.minutesUntil("Arrive 13:00 ACST", at(12, 30), false))  // Darwin, 30 min behind
        assertEquals(60, NavText.minutesUntil("Arrive 13:00 GMT+10", at(12, 0), false))
    }

    @Test
    fun clockFormats() {
        assertEquals(125, NavText.minutesUntil("Arrive 1:57 pm", at(11, 52), true))
        assertEquals(125, NavText.minutesUntil("Arrive 1:57", at(11, 52), true))   // 12-hour phone, no am/pm
        assertEquals(845, NavText.minutesUntil("Arrive 1:57", at(11, 52), false))  // 24-hour phone: 01:57
        assertEquals(30, NavText.minutesUntil("Arrive 00:10", at(23, 40), false))  // after midnight
        assertEquals(60, NavText.minutesUntil("13:57 ETA", at(12, 57), false))      // "ETA" isn't a zone
        assertEquals(null, NavText.minutesUntil("Head north", at(10, 0), false))
    }

    @Test
    fun distanceFormats() {
        assertEquals("850 m", NavText.formatDistance(846, false))
        assertEquals("5.1 km", NavText.formatDistance(5100, false))
        assertEquals("162 km", NavText.formatDistance(162_300, false))
        assertEquals("3.1 mi", NavText.formatDistance(5000, true))
    }
}
