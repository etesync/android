/*
 * Copyright © 2013 – 2015 Ricki Hirner (bitfire web engineering).
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the GNU Public License v3.0
 * which accompanies this distribution, and is available at
 * http://www.gnu.org/licenses/gpl.html
 */

package com.etesync.syncadapter.resource

import android.accounts.Account
import android.content.ContentProviderClient
import android.content.ContentUris
import android.content.ContentValues
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.ExtendedProperties
import android.provider.CalendarContract.Reminders
import androidx.core.content.contentValuesOf
import at.bitfire.synctools.icalendar.AssociatedEvents
import at.bitfire.synctools.icalendar.timezoneDefToTzId
import at.bitfire.synctools.mapping.UnknownProperty
import at.bitfire.synctools.mapping.calendar.AndroidEventBuilder
import at.bitfire.synctools.storage.LocalStorageClient
import at.bitfire.synctools.storage.calendar.AndroidCalendar
import at.bitfire.synctools.storage.calendar.AndroidCalendarProvider
import at.bitfire.synctools.storage.calendar.AndroidRecurringCalendar
import at.bitfire.synctools.storage.calendar.EventAndExceptions
import at.bitfire.synctools.storage.calendar.EventsContract.asSyncAdapter
import com.etebase.client.CollectionAccessLevel
import com.etesync.syncadapter.CachedCollection
import com.etesync.syncadapter.log.Logger
import com.etesync.syncadapter.model.JournalEntity
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.apache.commons.lang3.StringUtils
import java.time.ZoneId

class LocalCalendar(
        val androidCalendar: AndroidCalendar
): LocalCollection<LocalEvent> {

    companion object {
        const val LEGACY_UNKNOWN_PROPERTY_NAME = "unknown-property.v2"

        val defaultColor = -0x743cb6     // light green 500 - should be "8BC349"?

        fun parseColor(color_: String?): Int {
            if (color_.isNullOrBlank()) {
                return defaultColor
            }
            val color = color_.replaceFirst("^#".toRegex(), "")
            if (color.length == 8) {
                return (color.substring(0, 6).toLong(16) or (color.substring(6, 8).toLong(16) shl 24)).toInt()
            } else if (color.length == 6) {
                return (color.toLong(16) or (0xFF000000)).toInt()
            } else {
                return defaultColor
            }
        }

        fun calendarProvider(account: Account, provider: ContentProviderClient) =
                AndroidCalendarProvider(account, LocalStorageClient(provider))

        fun create(account: Account, provider: ContentProviderClient, journalEntity: JournalEntity): Long =
                calendarProvider(account, provider).createCalendar(newCalendarValues(account, valuesFromCollectionInfo(journalEntity, true)))

        fun create(account: Account, provider: ContentProviderClient, cachedCollection: CachedCollection): Long =
                calendarProvider(account, provider).createCalendar(newCalendarValues(account, valuesFromCachedCollection(cachedCollection, true)))

        private fun newCalendarValues(account: Account, values: ContentValues): ContentValues {
            values.put(Calendars.OWNER_ACCOUNT, account.name)
            // flag as visible & synchronizable at creation, might be changed by user at any time
            values.put(Calendars.VISIBLE, 1)
            values.put(Calendars.SYNC_EVENTS, 1)
            return values
        }

        fun find(account: Account, provider: ContentProviderClient, where: String? = null, whereArgs: Array<String>? = null): List<LocalCalendar> =
                calendarProvider(account, provider).findCalendars(where, whereArgs).map { LocalCalendar(it) }

        fun findByName(account: Account, provider: ContentProviderClient, name: String): LocalCalendar? =
                find(account, provider, "${Calendars.NAME}=?", arrayOf(name)).firstOrNull()

        private fun valuesFromCollectionInfo(journalEntity: JournalEntity, withColor: Boolean): ContentValues {
            val info = journalEntity.info
            val values = ContentValues()
            values.put(Calendars.NAME, info.uid)
            values.put(Calendars.CALENDAR_DISPLAY_NAME, info.displayName)

            if (withColor)
                values.put(Calendars.CALENDAR_COLOR, if (info.color != null) info.color else defaultColor)

            if (journalEntity.isReadOnly)
                values.put(Calendars.CALENDAR_ACCESS_LEVEL, Calendars.CAL_ACCESS_READ)
            else {
                values.put(Calendars.CALENDAR_ACCESS_LEVEL, Calendars.CAL_ACCESS_OWNER)
                values.put(Calendars.CAN_MODIFY_TIME_ZONE, 1)
                values.put(Calendars.CAN_ORGANIZER_RESPOND, 1)
            }

            info.timeZone?.let { tzData ->
                val tzId = timezoneDefToTzId(tzData)
                if (tzId != null && tzId in ZoneId.getAvailableZoneIds())
                    values.put(Calendars.CALENDAR_TIME_ZONE, tzId)
                else
                    Logger.log.warning("Ignoring unknown calendar default time zone $tzId")
            }
            values.put(Calendars.ALLOWED_REMINDERS, Reminders.METHOD_ALERT)
            values.put(Calendars.ALLOWED_AVAILABILITY, StringUtils.join(intArrayOf(Reminders.AVAILABILITY_TENTATIVE, Reminders.AVAILABILITY_FREE, Reminders.AVAILABILITY_BUSY), ","))
            values.put(Calendars.ALLOWED_ATTENDEE_TYPES, StringUtils.join(intArrayOf(CalendarContract.Attendees.TYPE_OPTIONAL, CalendarContract.Attendees.TYPE_REQUIRED, CalendarContract.Attendees.TYPE_RESOURCE), ", "))
            return values
        }

        private fun valuesFromCachedCollection(cachedCollection: CachedCollection, withColor: Boolean): ContentValues {
            val values = ContentValues()
            val col = cachedCollection.col
            val meta = cachedCollection.meta
            values.put(Calendars.NAME, col.uid)
            values.put(Calendars.CALENDAR_DISPLAY_NAME, meta.name)

            if (withColor)
                values.put(Calendars.CALENDAR_COLOR, parseColor(meta.color))

            if (col.accessLevel == CollectionAccessLevel.ReadOnly)
                values.put(Calendars.CALENDAR_ACCESS_LEVEL, Calendars.CAL_ACCESS_READ)
            else {
                values.put(Calendars.CALENDAR_ACCESS_LEVEL, Calendars.CAL_ACCESS_OWNER)
                values.put(Calendars.CAN_MODIFY_TIME_ZONE, 1)
                values.put(Calendars.CAN_ORGANIZER_RESPOND, 1)
            }

            values.put(Calendars.ALLOWED_REMINDERS, Reminders.METHOD_ALERT)
            values.put(Calendars.ALLOWED_AVAILABILITY, StringUtils.join(intArrayOf(Reminders.AVAILABILITY_TENTATIVE, Reminders.AVAILABILITY_FREE, Reminders.AVAILABILITY_BUSY), ","))
            values.put(Calendars.ALLOWED_ATTENDEE_TYPES, StringUtils.join(intArrayOf(CalendarContract.Attendees.TYPE_OPTIONAL, CalendarContract.Attendees.TYPE_REQUIRED, CalendarContract.Attendees.TYPE_RESOURCE), ", "))
            return values
        }
    }

    val recurringCalendar = AndroidRecurringCalendar(androidCalendar)

    val account: Account
        get() = androidCalendar.account

    val id: Long
        get() = androidCalendar.id

    val name: String?
        get() = androidCalendar.name

    val displayName: String?
        get() = androidCalendar.displayName

    override val url: String?
        get() = name

    fun update(journalEntity: JournalEntity, updateColor: Boolean) =
            androidCalendar.update(valuesFromCollectionInfo(journalEntity, updateColor))

    fun update(cachedCollection: CachedCollection, updateColor: Boolean) =
            androidCalendar.update(valuesFromCachedCollection(cachedCollection, updateColor))

    fun delete() = androidCalendar.delete()

    private var legacyDataMigrated = false

    /**
     * Renames the unknown properties of events that haven't been written since before 2020 to the name synctools
     * reads, without marking anything dirty.
     */
    fun migrateLegacyData() {
        if (legacyDataMigrated)
            return

        val provider = androidCalendar.client.provider
        // the provider doesn't limit extended properties to the account, so only touch rows of this calendar's events
        val legacyRows = mutableMapOf<Long, Long>()
        provider.query(ExtendedProperties.CONTENT_URI.asSyncAdapter(account),
                arrayOf(ExtendedProperties._ID, ExtendedProperties.EVENT_ID),
                "${ExtendedProperties.NAME}=?", arrayOf(LEGACY_UNKNOWN_PROPERTY_NAME), null)?.use { cursor ->
            while (cursor.moveToNext())
                legacyRows[cursor.getLong(0)] = cursor.getLong(1)
        }

        if (legacyRows.isNotEmpty()) {
            val eventIds = mutableSetOf<Long>()
            androidCalendar.iterateEventRows(arrayOf(Events._ID), null, null) { row ->
                eventIds += row.getAsLong(Events._ID)
            }
            var migrated = 0
            for ((rowId, eventId) in legacyRows)
                if (eventId in eventIds) {
                    provider.update(ContentUris.withAppendedId(ExtendedProperties.CONTENT_URI, rowId).asSyncAdapter(account),
                            contentValuesOf(ExtendedProperties.NAME to UnknownProperty.CONTENT_ITEM_TYPE), null, null)
                    migrated++
                }
            Logger.log.info("Migrated $migrated unknown properties of calendar $id to the current format")
        }
        legacyDataMigrated = true
    }


    private fun queryEvents(where: String?, whereArgs: Array<String>?): List<LocalEvent> = runBlocking {
        recurringCalendar.queryEventsAndExceptions(where, whereArgs).toList()
    }.map { LocalEvent(this, it) }

    override fun findDeleted() =
            queryEvents("${Events.DELETED}!=0", null)

    override fun findDirty(limit: Int?): List<LocalEvent> {
        val ids = mutableListOf<Long>()
        androidCalendar.iterateEventRows(arrayOf(Events._ID),
                "${Events.DIRTY}!=0 AND ${Events.DELETED}==0 AND ${Events.ORIGINAL_ID} IS NULL", null) { row ->
            if (limit == null || ids.size < limit)
                ids += row.getAsLong(Events._ID)
        }
        return ids.sorted().mapNotNull { id ->
            runBlocking { recurringCalendar.getById(id) }?.let { LocalEvent(this, it) }
        }.onEach { it.increaseSequence() }
    }

    override fun findWithoutFileName(): List<LocalEvent> =
            queryEvents("${Events._SYNC_ID} IS NULL", null)

    override fun findAll(): List<LocalEvent> =
            queryEvents(null, null)

    override fun findByUid(uid: String): LocalEvent? =
            queryEvents("${LocalEvent.COLUMN_UID}=?", arrayOf(uid)).firstOrNull()

    override fun findByFilename(filename: String): LocalEvent? =
            queryEvents("${Events._SYNC_ID}=?", arrayOf(filename)).firstOrNull()

    fun processDirtyExceptions() {
        recurringCalendar.processDeletedExceptions()
        recurringCalendar.processDirtyExceptions()
    }

    override fun count(): Long =
            androidCalendar.countEvents(null, null).toLong()

    /** Fix all of the etags of all of the non-dirty events to be non-null.
     * Currently set to all ones..  */
    fun fixEtags() {
        val newEtag = "1111111111111111111111111111111111111111111111111111111111111111"
        val fixed = androidCalendar.updateEventRows(contentValuesOf(LocalEvent.COLUMN_ETAG to newEtag),
                "${Events.DIRTY}=0 AND ${LocalEvent.COLUMN_ETAG} IS NULL", null)
        Logger.log.info("Fixed entries: $fixed")
    }


    /** Adds an event that was downloaded or imported; imported events are added as dirty, so that they're uploaded. */
    fun add(events: AssociatedEvents, fileName: String?, eTag: String?, asDirty: Boolean = false): Long =
            recurringCalendar.addEventAndExceptions(build(events, fileName, eTag, asDirty))

    fun update(local: LocalEvent, events: AssociatedEvents, fileName: String?, eTag: String?, asDirty: Boolean = false) =
            local.update(build(events, fileName, eTag, asDirty))

    private fun build(events: AssociatedEvents, fileName: String?, eTag: String?, asDirty: Boolean): EventAndExceptions {
        migrateLegacyData()
        val built = AndroidEventBuilder(androidCalendar, fileName, eTag, null, 0).build(events)
        for (entity in listOf(built.main) + built.exceptions) {
            if (asDirty)
                entity.entityValues.put(Events.DIRTY, 1)
            // the calendar only allows alert reminders
            for (row in entity.subValues)
                if (row.uri == Reminders.CONTENT_URI && row.values.getAsInteger(Reminders.METHOD) == Reminders.METHOD_EMAIL)
                    row.values.put(Reminders.METHOD, Reminders.METHOD_ALERT)
        }
        return built
    }
}

