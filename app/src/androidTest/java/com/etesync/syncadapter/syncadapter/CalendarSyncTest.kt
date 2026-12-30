package com.etesync.syncadapter.syncadapter

import android.content.ContentUris
import android.content.ContentValues
import android.provider.CalendarContract
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.ExtendedProperties
import at.bitfire.synctools.mapping.UnknownProperty
import com.etebase.client.Collection
import net.fortuna.ical4j.model.Property
import com.etesync.syncadapter.Constants
import com.etesync.syncadapter.resource.LocalCalendar
import com.etesync.syncadapter.resource.uid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class CalendarSyncTest : SyncTestBase() {

    private fun ics(uid: String, summary: String, extra: String = "") = """
        BEGIN:VCALENDAR
        VERSION:2.0
        PRODID:-//EteSync//Sync tests//EN
        BEGIN:VEVENT
        UID:$uid
        DTSTAMP:20261229T120000Z
        DTSTART;TZID=Europe/Vienna:20270105T100000
        DTEND;TZID=Europe/Vienna:20270105T110000
        SUMMARY:$summary
        EXTRA
        END:VEVENT
        END:VCALENDAR
    """.trimIndent().replace("EXTRA", extra.trimIndent()).replace(Regex("\n\\s*\n"), "\n").replace("\n", "\r\n")

    private fun localCalendars(): List<LocalCalendar> =
            context.contentResolver.acquireContentProviderClient(CalendarContract.AUTHORITY)!!.useClient {
                LocalCalendar.find(account, it, null, null)
            }

    private fun localCalendar(): LocalCalendar = localCalendars().single()

    /** The calendar's events by UID, failing on duplicates. */
    private fun localEvents(calendar: LocalCalendar = localCalendar()): Map<String, ParsedItem> {
        val events = calendar.findAll().map { ParsedItem(it.toAssociatedEvents(persistGeneratedUid = false)) }
        val byUid = events.associateBy { it.uid!! }
        assertEquals("Duplicate events: ${events.map { it.uid }}", events.size, byUid.size)
        return byUid
    }

    private fun localEventId(uid: String): Long =
            localCalendar().findAll().single { it.uuid == uid }.id!!

    private fun remoteEvents(collection: Collection): Map<String, ParsedItem> =
            otherDevice.items(collection).mapValues { (_, item) ->
                ParsedItem.events(item.contentString).single()
            }

    private fun createRemoteCalendar(): Collection =
            otherDevice.createCollection(Constants.ETEBASE_TYPE_CALENDAR, "Test calendar")

    // the way a calendar app changes events: through the provider, not as a sync adapter
    private fun userInsertEvent(title: String): Long {
        val values = ContentValues()
        values.put(Events.CALENDAR_ID, localCalendar().id)
        values.put(Events.TITLE, title)
        values.put(Events.DTSTART, 1_800_000_000_000L)
        values.put(Events.DTEND, 1_800_003_600_000L)
        values.put(Events.EVENT_TIMEZONE, "Europe/Vienna")
        return ContentUris.parseId(context.contentResolver.insert(Events.CONTENT_URI, values)!!)
    }

    private fun userUpdateTitle(id: Long, title: String) {
        val values = ContentValues()
        values.put(Events.TITLE, title)
        assertEquals(1, context.contentResolver.update(ContentUris.withAppendedId(Events.CONTENT_URI, id), values, null, null))
    }

    private fun userDelete(id: Long) =
            assertEquals(1, context.contentResolver.delete(ContentUris.withAppendedId(Events.CONTENT_URI, id), null, null))

    override fun waitForProviderCleanup() =
            waitUntil("the calendar provider to remove the account's calendars") { localCalendars().isEmpty() }

    @Test
    fun remoteChangesReachTheDevice() {
        val calendar = createRemoteCalendar()
        val uid = UUID.randomUUID().toString()
        otherDevice.add(calendar, uid, ics(uid, "Created elsewhere"))

        syncCalendars()
        assertEquals("Test calendar", localCalendar().displayName)
        val event = localEvents().getValue(uid)
        assertEquals("Created elsewhere", event.summary)
        assertEquals("Europe/Vienna", event.dtStartZone)

        otherDevice.update(calendar, uid, ics(uid, "Changed elsewhere"))
        syncCalendars()
        assertEquals("Changed elsewhere", localEvents().getValue(uid).summary)

        otherDevice.delete(calendar, uid)
        syncCalendars()
        assertTrue(localEvents().isEmpty())
    }

    @Test
    fun localChangesReachTheServer() {
        val calendar = createRemoteCalendar()
        syncCalendars()

        val id = userInsertEvent("Created on the phone")
        syncCalendars()
        val uploaded = remoteEvents(calendar).values.single()
        assertEquals("Created on the phone", uploaded.summary)
        assertEquals(uploaded.uid, localEvents().keys.single())

        userUpdateTitle(id, "Changed on the phone")
        syncCalendars()
        assertEquals("Changed on the phone", remoteEvents(calendar).getValue(uploaded.uid!!).summary)

        userDelete(id)
        syncCalendars()
        assertTrue(otherDevice.items(calendar).isEmpty())
        assertTrue(localEvents().isEmpty())
    }

    @Test
    fun recurringEventKeepsExceptionsThroughALocalEdit() {
        val calendar = createRemoteCalendar()
        val uid = UUID.randomUUID().toString()
        val content = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//EteSync//Sync tests//EN
            BEGIN:VEVENT
            UID:$uid
            DTSTAMP:20261229T120000Z
            DTSTART;TZID=Europe/Vienna:20270105T100000
            DTEND;TZID=Europe/Vienna:20270105T110000
            RRULE:FREQ=WEEKLY;COUNT=5
            EXDATE;TZID=Europe/Vienna:20270112T100000
            SUMMARY:Weekly
            X-ETESYNC-TEST:kept
            END:VEVENT
            BEGIN:VEVENT
            UID:$uid
            DTSTAMP:20261229T120000Z
            RECURRENCE-ID;TZID=Europe/Vienna:20270119T100000
            DTSTART;TZID=Europe/Vienna:20270119T140000
            DTEND;TZID=Europe/Vienna:20270119T150000
            SUMMARY:Moved
            END:VEVENT
            END:VCALENDAR
        """.trimIndent().replace("\n", "\r\n")
        otherDevice.add(calendar, uid, content)
        syncCalendars()

        val local = localEvents().getValue(uid)
        assertEquals(1, local.rRules.size)
        assertEquals(1, local.exDates.size)
        assertEquals("Moved", local.exceptionSummaries.single())

        userUpdateTitle(localEventId(uid), "Weekly, renamed")
        syncCalendars()

        val remote = remoteEvents(calendar).getValue(uid)
        assertEquals("Weekly, renamed", remote.summary)
        assertEquals("Europe/Vienna", remote.dtStartZone)
        assertEquals("FREQ=WEEKLY;COUNT=5", remote.rRules.single())
        assertEquals(1, remote.exDates.size)
        assertEquals("Moved", remote.exceptionSummaries.single())
        assertEquals("kept", remote.property("X-ETESYNC-TEST"))
    }

    @Test
    fun wipeAndLoginRestoresEverything() {
        val calendar = createRemoteCalendar()
        val remoteUid = UUID.randomUUID().toString()
        otherDevice.add(calendar, remoteUid, ics(remoteUid, "From elsewhere"))
        syncCalendars()
        userInsertEvent("From the phone")
        syncCalendars()

        val before = localEvents().mapValues { it.value.summary }
        assertEquals(2, before.size)
        val etagsBefore = otherDevice.items(calendar).mapValues { it.value.etag }

        wipe()
        account = login()
        syncCalendars()
        syncCalendars()

        assertEquals(before, localEvents().mapValues { it.value.summary })
        // nothing re-uploaded or duplicated on the server
        assertEquals(etagsBefore, otherDevice.items(calendar).mapValues { it.value.etag })
    }

    @Test
    fun syncingAgainChangesNothing() {
        val calendar = createRemoteCalendar()
        val uid = UUID.randomUUID().toString()
        otherDevice.add(calendar, uid, ics(uid, "Stable"))
        syncCalendars()
        userInsertEvent("Also stable")
        syncCalendars()

        val etags = otherDevice.items(calendar).mapValues { it.value.etag }
        val local = localEvents().mapValues { it.value.summary }
        syncCalendars()
        syncCalendars()

        assertEquals(etags, otherDevice.items(calendar).mapValues { it.value.etag })
        assertEquals(local, localEvents().mapValues { it.value.summary })
        assertTrue("Events left dirty", localCalendar().findDirty(null).isEmpty())
    }

    @Test
    fun emailRemindersBecomeAlerts() {
        val calendar = createRemoteCalendar()
        val uid = UUID.randomUUID().toString()
        otherDevice.add(calendar, uid, ics(uid, "With reminders", """
            BEGIN:VALARM
            ACTION:EMAIL
            TRIGGER:-PT15M
            SUMMARY:Reminder
            DESCRIPTION:Reminder
            ATTENDEE:mailto:someone@example.com
            END:VALARM
            BEGIN:VALARM
            ACTION:DISPLAY
            TRIGGER:-PT5M
            DESCRIPTION:Reminder
            END:VALARM
        """.trimIndent()))
        syncCalendars()

        val reminders = context.contentResolver.query(CalendarContract.Reminders.CONTENT_URI,
                arrayOf(CalendarContract.Reminders.MINUTES, CalendarContract.Reminders.METHOD),
                "${CalendarContract.Reminders.EVENT_ID}=?", arrayOf(localEventId(uid).toString()), null)!!.use { cursor ->
            val result = mutableMapOf<Int, Int>()
            while (cursor.moveToNext())
                result[cursor.getInt(0)] = cursor.getInt(1)
            result
        }
        assertEquals(mapOf(15 to CalendarContract.Reminders.METHOD_ALERT, 5 to CalendarContract.Reminders.METHOD_ALERT), reminders)
    }

    @Test
    fun allDayEventsStayAllDay() {
        val calendar = createRemoteCalendar()
        val uid = UUID.randomUUID().toString()
        otherDevice.add(calendar, uid, """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//EteSync//Sync tests//EN
            BEGIN:VEVENT
            UID:$uid
            DTSTAMP:20261229T120000Z
            DTSTART;VALUE=DATE:20270105
            DTEND;VALUE=DATE:20270106
            SUMMARY:All day
            END:VEVENT
            END:VCALENDAR
        """.trimIndent().replace("\n", "\r\n"))
        syncCalendars()

        context.contentResolver.query(ContentUris.withAppendedId(Events.CONTENT_URI, localEventId(uid)),
                arrayOf(Events.ALL_DAY, Events.DTSTART), null, null, null)!!.use { cursor ->
            assertTrue(cursor.moveToNext())
            assertEquals(1, cursor.getInt(0))
            assertEquals(1_799_107_200_000L, cursor.getLong(1))
        }

        userUpdateTitle(localEventId(uid), "All day, renamed")
        syncCalendars()
        val remote = remoteEvents(calendar).getValue(uid)
        assertEquals("All day, renamed", remote.summary)
        assertEquals("20270105", remote.property(Property.DTSTART))
    }

    /** Unknown properties of events that older versions haven't written since before 2020 */
    @Test
    fun dataOfOlderAppVersionsIsKept() {
        val calendar = createRemoteCalendar()
        val uid = UUID.randomUUID().toString()
        otherDevice.add(calendar, uid, ics(uid, "Old event", "X-ETESYNC-TEST:kept"))
        syncCalendars()
        val etags = otherDevice.items(calendar).mapValues { it.value.etag }
        val eventId = localEventId(uid)

        val extUri = ExtendedProperties.CONTENT_URI.buildUpon()
                .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
                .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_NAME, account.name)
                .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_TYPE, account.type)
                .build()
        val names = {
            context.contentResolver.query(extUri, arrayOf(ExtendedProperties.NAME),
                    "${ExtendedProperties.EVENT_ID}=?", arrayOf(eventId.toString()), null)!!.use { cursor ->
                generateSequence { if (cursor.moveToNext()) cursor.getString(0) else null }.toList()
            }
        }
        val rowId = context.contentResolver.query(extUri, arrayOf(ExtendedProperties._ID),
                "${ExtendedProperties.EVENT_ID}=? AND ${ExtendedProperties.NAME}=?",
                arrayOf(eventId.toString(), UnknownProperty.CONTENT_ITEM_TYPE), null)!!.use { cursor ->
            assertTrue(cursor.moveToNext())
            cursor.getLong(0)
        }
        // the provider only updates extended properties by row id
        val rowUri = ContentUris.withAppendedId(ExtendedProperties.CONTENT_URI, rowId).buildUpon()
                .encodedQuery(extUri.encodedQuery)
                .build()
        assertEquals(1, context.contentResolver.update(rowUri, ContentValues().apply {
            put(ExtendedProperties.NAME, LocalCalendar.LEGACY_UNKNOWN_PROPERTY_NAME)
        }, null, null))

        syncCalendars()
        assertEquals(listOf(UnknownProperty.CONTENT_ITEM_TYPE), names())
        context.contentResolver.query(ContentUris.withAppendedId(Events.CONTENT_URI, eventId),
                arrayOf(Events.DIRTY), null, null, null)!!.use { cursor ->
            assertTrue(cursor.moveToNext())
            assertEquals(0, cursor.getInt(0))
        }
        assertEquals(etags, otherDevice.items(calendar).mapValues { it.value.etag })

        userUpdateTitle(eventId, "Old event, edited")
        syncCalendars()
        val remote = remoteEvents(calendar).getValue(uid)
        assertEquals("Old event, edited", remote.summary)
        assertEquals("kept", remote.property("X-ETESYNC-TEST"))
    }

    /** Some clients keep adding the same property; more rows than a transaction allows used to block the event. */
    @Test
    fun repeatedPropertiesDontBlockAnEvent() {
        val calendar = createRemoteCalendar()
        val uid = UUID.randomUUID().toString()
        otherDevice.add(calendar, uid, ics(uid, "Repeated", (List(600) { "X-APPLE-SORT-ORDER:0" } + "X-ETESYNC-TEST:kept").joinToString("\n")))
        syncCalendars()
        assertEquals("Repeated", localEvents().getValue(uid).summary)

        userUpdateTitle(localEventId(uid), "Repeated, edited")
        syncCalendars()
        val remote = remoteEvents(calendar).getValue(uid)
        assertEquals("Repeated, edited", remote.summary)
        assertEquals("kept", remote.property("X-ETESYNC-TEST"))
        assertEquals(1, Regex("X-APPLE-SORT-ORDER:0").findAll(otherDevice.items(calendar).getValue(uid).contentString).count())
    }

    @Test
    fun richEventSurvivesALocalEdit() {
        val calendar = createRemoteCalendar()
        val uid = UUID.randomUUID().toString()
        val original = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//EteSync//Sync tests//EN
            BEGIN:VEVENT
            UID:$uid
            DTSTAMP:20261229T120000Z
            DTSTART;TZID=America/New_York:20270105T100000
            DTEND;TZID=America/New_York:20270105T113000
            SUMMARY:Planning meeting
            LOCATION:Room 4
            DESCRIPTION:Bring the numbers
            URL:https://example.com/meeting
            CATEGORIES:Work,Planning
            COLOR:darkred
            CLASS:PRIVATE
            STATUS:TENTATIVE
            TRANSP:TRANSPARENT
            PRIORITY:1
            ORGANIZER:mailto:olga@example.com
            ATTENDEE;CN=Ann Attendee;PARTSTAT=ACCEPTED:mailto:ann@example.com
            ATTENDEE;CN=Otto Optional;PARTSTAT=TENTATIVE;ROLE=OPT-PARTICIPANT:mailto:otto@example.com
            X-MICROSOFT-CDO-BUSYSTATUS:TENTATIVE
            X-ETESYNC-TEST:kept
            BEGIN:VALARM
            ACTION:DISPLAY
            TRIGGER:-PT10M
            DESCRIPTION:Planning meeting
            END:VALARM
            END:VEVENT
            END:VCALENDAR
        """.trimIndent().replace("\n", "\r\n")
        otherDevice.add(calendar, uid, original)
        syncCalendars()

        userUpdateTitle(localEventId(uid), "Planning meeting, moved")
        syncCalendars()

        val expected = ParsedItem.events(original).single()
        val uploaded = remoteEvents(calendar).getValue(uid)
        assertEquals("Planning meeting, moved", uploaded.summary)
        val ignored = setOf(Property.SUMMARY, Property.DTSTAMP, Property.LAST_MODIFIED, Property.SEQUENCE)
        val uploadedLines = uploaded.propertyLines(ignored)
        val lost = expected.propertyLines(ignored) - uploadedLines.toSet()
        assertTrue("Lost in the upload: $lost\nUploaded: $uploadedLines", lost.isEmpty())
        assertEquals(expected.alarmTriggers, uploaded.alarmTriggers)
    }

    @Test
    fun calendarChangesElsewhereReachTheDevice() {
        val calendar = createRemoteCalendar()
        val uid = UUID.randomUUID().toString()
        otherDevice.add(calendar, uid, ics(uid, "In a calendar that changes"))
        syncCalendars()

        otherDevice.updateCollection(calendar, "Renamed calendar", "#FF0000")
        val added = otherDevice.createCollection(Constants.ETEBASE_TYPE_CALENDAR, "Added calendar")
        syncCalendars()
        assertEquals(setOf("Renamed calendar", "Added calendar"), localCalendars().map { it.displayName }.toSet())
        val renamed = localCalendars().single { it.displayName == "Renamed calendar" }
        assertEquals(0xFFFF0000.toInt(), calendarColor(renamed.id))
        assertEquals(setOf(uid), localEvents(renamed).keys)

        otherDevice.deleteCollection(calendar)
        syncCalendars()
        assertEquals(listOf("Added calendar"), localCalendars().map { it.displayName })

        otherDevice.deleteCollection(added)
        syncCalendars()
        assertTrue(localCalendars().isEmpty())
    }

    private fun calendarColor(id: Long): Int =
            context.contentResolver.query(ContentUris.withAppendedId(CalendarContract.Calendars.CONTENT_URI, id),
                    arrayOf(CalendarContract.Calendars.CALENDAR_COLOR), null, null, null)!!.use { cursor ->
                assertTrue(cursor.moveToNext())
                cursor.getInt(0)
            }
}
