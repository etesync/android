package com.etesync.syncadapter.syncadapter

import android.content.ContentUris
import android.content.ContentValues
import android.provider.CalendarContract
import android.provider.CalendarContract.Events
import at.bitfire.ical4android.AndroidCalendar
import at.bitfire.ical4android.Event
import com.etebase.client.Collection
import com.etesync.syncadapter.Constants
import com.etesync.syncadapter.resource.LocalCalendar
import com.etesync.syncadapter.resource.LocalEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.StringReader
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
        $extra
        END:VEVENT
        END:VCALENDAR
    """.trimIndent().replace(Regex("\n\\s*\n"), "\n").replace("\n", "\r\n")

    private fun localCalendars(): List<LocalCalendar> =
            context.contentResolver.acquireContentProviderClient(CalendarContract.AUTHORITY)!!.useClient {
                AndroidCalendar.find(account, it, LocalCalendar.Factory, null, null)
            }

    private fun localCalendar(): LocalCalendar = localCalendars().single()

    /** The calendar's events by UID, failing on duplicates. */
    private fun localEvents(): Map<String, Event> {
        val events = localCalendar().findAll().map { requireNotNull(it.event) }
        val byUid = events.associateBy { it.uid!! }
        assertEquals("Duplicate events: ${events.map { it.uid }}", events.size, byUid.size)
        return byUid
    }

    private fun localEventId(uid: String): Long =
            localCalendar().findAll().single { it.event?.uid == uid }.id!!

    private fun remoteEvents(collection: Collection): Map<String, Event> =
            otherDevice.items(collection).mapValues { (_, item) ->
                Event.eventsFromReader(StringReader(item.contentString)).single()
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
        assertEquals("Europe/Vienna", event.dtStart?.timeZone?.id)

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
        assertEquals("Moved", local.exceptions.single().summary)

        userUpdateTitle(localEventId(uid), "Weekly, renamed")
        syncCalendars()

        val remote = remoteEvents(calendar).getValue(uid)
        assertEquals("Weekly, renamed", remote.summary)
        assertEquals("Europe/Vienna", remote.dtStart?.timeZone?.id)
        assertEquals("FREQ=WEEKLY;COUNT=5", remote.rRules.single().value)
        assertEquals(1, remote.exDates.size)
        assertEquals("Moved", remote.exceptions.single().summary)
        assertTrue(remote.unknownProperties.any { it.name == "X-ETESYNC-TEST" && it.value == "kept" })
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
}
