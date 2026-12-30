package com.etesync.syncadapter.resource

import net.fortuna.ical4j.model.Property
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ItemParsingTest {

    private fun calendar(vararg components: String) =
            (listOf("BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//EteSync//Tests//EN") + components + "END:VCALENDAR")
                    .joinToString("\r\n")

    @Test
    fun eventsWithoutUidGetARandomOne() {
        val events = ItemParsing.parseEvents(calendar(
                "BEGIN:VEVENT", "DTSTAMP:20261229T120000Z", "DTSTART:20270105T100000Z", "SUMMARY:One", "END:VEVENT",
                "BEGIN:VEVENT", "DTSTAMP:20261229T120000Z", "DTSTART:20270106T100000Z", "SUMMARY:Two", "END:VEVENT"))

        assertEquals(2, events.size)
        val uids = events.map { it.uid }
        assertTrue(uids.all { !it.isNullOrBlank() })
        assertEquals(2, uids.toSet().size)
    }

    @Test
    fun tasksWithoutUidGetARandomOne() {
        val task = ItemParsing.parseTasks(calendar(
                "BEGIN:VTODO", "DTSTAMP:20261229T120000Z", "SUMMARY:Task", "END:VTODO")).single()

        assertFalse(task.uid.isNullOrBlank())
    }

    @Test
    fun exceptionsAreGroupedWithTheirEvent() {
        val event = ItemParsing.parseEvents(calendar(
                "BEGIN:VEVENT", "UID:recurring", "DTSTAMP:20261229T120000Z", "DTSTART:20270105T100000Z",
                "RRULE:FREQ=WEEKLY;COUNT=3", "SUMMARY:Weekly", "END:VEVENT",
                "BEGIN:VEVENT", "UID:recurring", "DTSTAMP:20261229T120000Z", "RECURRENCE-ID:20270112T100000Z",
                "DTSTART:20270112T120000Z", "SUMMARY:Moved", "END:VEVENT")).single()

        assertEquals("recurring", event.uid)
        assertNotNull(event.main)
        assertEquals(1, event.exceptions.size)
    }

    @Test
    fun eventPreview() {
        val preview = EventPreview.fromIcs(calendar(
                "BEGIN:VEVENT", "UID:preview", "DTSTAMP:20261229T120000Z",
                "DTSTART;TZID=Europe/Vienna:20270105T100000", "DTEND;TZID=Europe/Vienna:20270105T110000",
                "SUMMARY:Meeting", "LOCATION:Office",
                "ORGANIZER:mailto:boss@example.com", "ATTENDEE:mailto:me@example.com",
                "BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER:-PT15M", "DESCRIPTION:Reminder", "END:VALARM",
                "END:VEVENT"))!!

        assertEquals("Meeting", preview.summary)
        assertEquals("Office", preview.location)
        assertFalse(preview.isAllDay)
        assertEquals(1_799_139_600_000L, preview.dtStartMillis)
        assertEquals(1_799_143_200_000L, preview.dtEndMillis)
        assertEquals("mailto:boss@example.com", preview.organizer?.value)
        assertEquals(1, preview.attendees.size)
        assertEquals("-PT15M", preview.alarms.single().triggerValue)
    }

    @Test
    fun allDayEventPreview() {
        val preview = EventPreview.fromIcs(calendar(
                "BEGIN:VEVENT", "UID:allday", "DTSTAMP:20261229T120000Z",
                "DTSTART;VALUE=DATE:20270105", "SUMMARY:Holiday", "END:VEVENT"))!!

        assertTrue(preview.isAllDay)
        assertEquals(1_799_107_200_000L, preview.dtStartMillis)
    }

    @Test
    fun taskWithOnlyOverridesUsesTheFirstOne() {
        val task = ItemParsing.parseTasks(calendar(
                "BEGIN:VTODO", "UID:overrides", "DTSTAMP:20261229T120000Z", "RECURRENCE-ID:20270105T100000Z",
                "SUMMARY:First", "END:VTODO",
                "BEGIN:VTODO", "UID:overrides", "DTSTAMP:20261229T120000Z", "RECURRENCE-ID:20270112T100000Z",
                "SUMMARY:Second", "END:VTODO")).single()

        val main = task.main!!
        assertEquals("overrides", task.uid)
        assertEquals("First", main.getProperty<Property>(Property.SUMMARY).get().value)
        assertFalse(main.getProperty<Property>(Property.RECURRENCE_ID).isPresent)
        assertEquals(1, task.exceptions.size)
    }

    @Test
    fun exactDuplicatePropertiesAreDropped() {
        val repeated = List(600) { "X-APPLE-SORT-ORDER:0" }
        val event = ItemParsing.parseEvents(calendar(
                *(listOf("BEGIN:VEVENT", "UID:repeated", "DTSTAMP:20261229T120000Z", "DTSTART:20270105T100000Z",
                        "X-OTHER:1", "X-OTHER:2", "X-OTHER;X-PARAM=a:1") + repeated + "END:VEVENT").toTypedArray())).single()
        val task = ItemParsing.parseTasks(calendar(
                *(listOf("BEGIN:VTODO", "UID:repeated", "DTSTAMP:20261229T120000Z") + repeated + "END:VTODO").toTypedArray())).single()

        assertEquals(listOf("0"), event.main!!.getProperties<Property>("X-APPLE-SORT-ORDER").map { it.value })
        assertEquals(listOf("1", "2", "1"), event.main!!.getProperties<Property>("X-OTHER").map { it.value })
        assertEquals(1, task.main!!.getProperties<Property>("X-APPLE-SORT-ORDER").size)
    }
}
