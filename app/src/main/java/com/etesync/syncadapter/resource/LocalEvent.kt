/*
 * Copyright © 2013 – 2015 Ricki Hirner (bitfire web engineering).
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the GNU Public License v3.0
 * which accompanies this distribution, and is available at
 * http://www.gnu.org/licenses/gpl.html
 */

package com.etesync.syncadapter.resource

import android.content.ContentValues
import android.provider.CalendarContract.Events
import android.text.TextUtils
import androidx.core.content.contentValuesOf
import at.bitfire.synctools.icalendar.AssociatedEvents
import at.bitfire.synctools.icalendar.ICalendarGenerator
import at.bitfire.synctools.icalendar.ical4jVersion
import at.bitfire.synctools.mapping.calendar.AndroidEventHandler
import at.bitfire.synctools.mapping.calendar.DefaultProdIdGenerator
import at.bitfire.synctools.mapping.calendar.SequenceUpdater
import at.bitfire.synctools.storage.calendar.EventAndExceptions
import at.bitfire.synctools.storage.calendar.EventsContract
import com.etesync.syncadapter.Constants
import com.etesync.syncadapter.log.Logger
import java.io.StringWriter
import java.util.UUID
import java.util.logging.Level

class LocalEvent(
    val calendar: LocalCalendar,
    val androidEvent: EventAndExceptions
) : LocalResource<AssociatedEvents> {

    companion object {
        const val COLUMN_ETAG = EventsContract.COLUMN_ETAG
        const val COLUMN_UID = Events.UID_2445
        const val COLUMN_SEQUENCE = EventsContract.COLUMN_SEQUENCE

        val prodId = Constants.PRODID_BASE + " ical4j/" + ical4jVersion
    }

    private val mainValues: ContentValues
        get() = androidEvent.main.entityValues

    val id: Long
        get() = mainValues.getAsLong(Events._ID)

    override val fileName: String?
        get() = mainValues.getAsString(Events._SYNC_ID)

    val eTag: String?
        get() = mainValues.getAsString(COLUMN_ETAG)

    override val uuid: String?
        get() = mainValues.getAsString(COLUMN_UID)

    val title: String?
        get() = mainValues.getAsString(Events.TITLE)

    override val isLocalOnly: Boolean
        get() = TextUtils.isEmpty(eTag)

    /** SEQUENCE to store after a successful upload, as determined by [increaseSequence] */
    private var updatedSequence: Int? = null

    /** Increases the SEQUENCE for upload when required; the new value is stored by [clearDirty]. */
    fun increaseSequence() {
        updatedSequence = SequenceUpdater().increaseSequence(androidEvent.main)
    }

    /**
     * The event as iCalendar components. A generated UID is stored so that later uploads use the same one,
     * unless [persistGeneratedUid] is false (for events of other accounts).
     */
    fun toAssociatedEvents(persistGeneratedUid: Boolean = true): AssociatedEvents {
        val result = AndroidEventHandler(calendar.account.name, DefaultProdIdGenerator(prodId)).mapToVEvents(androidEvent)
        if (result.generatedUid && persistGeneratedUid)
            updateMainRow(contentValuesOf(COLUMN_UID to result.uid))
        return result.associatedEvents
    }

    override val content: String
        get() {
            Logger.log.log(Level.FINE, "Preparing upload of event $fileName")
            val writer = StringWriter()
            ICalendarGenerator().write(toAssociatedEvents(), writer)
            return writer.toString()
        }

    fun update(data: EventAndExceptions) {
        calendar.recurringCalendar.updateEventAndExceptions(id, data)
    }

    override fun delete(): Int {
        calendar.recurringCalendar.deleteEventAndExceptions(id)
        return 1
    }

    override fun legacyPrepareForUpload(fileName: String?) {
        val uid = uuid ?: UUID.randomUUID().toString()
        updateMainRow(contentValuesOf(
                Events._SYNC_ID to (fileName ?: uid),
                COLUMN_UID to uid
        ))
    }

    override fun prepareForUpload(fileName: String, uid: String) {
        updateMainRow(contentValuesOf(
                Events._SYNC_ID to fileName,
                COLUMN_UID to uid
        ))
    }

    override fun resetDeleted() {
        updateMainRow(contentValuesOf(Events.DELETED to 0))
    }

    override fun clearDirty(eTag: String?) {
        val values = contentValuesOf(Events.DIRTY to 0)
        if (eTag != null)
            values.put(COLUMN_ETAG, eTag)
        updatedSequence?.let { values.put(COLUMN_SEQUENCE, it) }
        updateMainRow(values)
    }

    /** Updates the main event row in the provider and in memory, so that later mapping sees the new values. */
    private fun updateMainRow(values: ContentValues) {
        calendar.androidCalendar.updateEventRow(id, values)
        mainValues.putAll(values)
    }

    override fun toString() = "LocalEvent(id=$id, fileName=$fileName, uid=$uuid)"
}
