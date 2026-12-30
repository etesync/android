/*
 * Copyright © 2013 – 2015 Ricki Hirner (bitfire web engineering).
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the GNU Public License v3.0
 * which accompanies this distribution, and is available at
 * http://www.gnu.org/licenses/gpl.html
 */

package com.etesync.syncadapter.syncadapter

import android.accounts.Account
import android.content.Context
import android.content.SyncResult
import android.os.Bundle
import at.bitfire.synctools.storage.LocalStorageException
import at.bitfire.synctools.icalendar.AssociatedEvents
import com.etesync.syncadapter.resource.ItemParsing
import com.etesync.syncadapter.resource.uid
import at.bitfire.synctools.exception.InvalidICalendarException
import com.etebase.client.Item
import com.etesync.syncadapter.AccountSettings
import com.etesync.syncadapter.Constants
import com.etesync.syncadapter.R
import com.etesync.journalmanager.Exceptions
import com.etesync.journalmanager.JournalEntryManager
import com.etesync.syncadapter.log.Logger
import com.etesync.syncadapter.model.CollectionInfo
import com.etesync.journalmanager.model.SyncEntry
import com.etesync.syncadapter.resource.LocalCalendar
import com.etesync.syncadapter.resource.LocalEvent
import com.etesync.syncadapter.utils.EventEmailInvitation
import okhttp3.HttpUrl
import java.io.IOException
import net.fortuna.ical4j.model.Property
import net.fortuna.ical4j.model.component.VEvent
import net.fortuna.ical4j.model.property.Attendee
import net.fortuna.ical4j.model.property.Organizer
import kotlin.jvm.optionals.getOrNull

/**
 *
 * Synchronization manager for CardDAV collections; handles contacts and groups.
 */
class CalendarSyncManager @Throws(Exceptions.IntegrityException::class, Exceptions.GenericCryptoException::class)
constructor(context: Context, account: Account, settings: AccountSettings, extras: Bundle, authority: String, result: SyncResult, calendar: LocalCalendar, private val remote: HttpUrl) : SyncManager<LocalEvent>(context, account, settings, extras, authority, result, calendar.name!!, CollectionInfo.Type.CALENDAR, account.name) {

    override val syncErrorTitle: String
        get() = context.getString(R.string.sync_error_calendar, account.name)

    override val syncSuccessfullyTitle: String
        get() = context.getString(R.string.sync_successfully_calendar, localCalendar().displayName,
                account.name)

    init {
        localCollection = calendar
    }

    override fun notificationId(): Int {
        return Constants.NOTIFICATION_CALENDAR_SYNC
    }

    @Throws(LocalStorageException::class)
    override fun prepare(): Boolean {
        if (!super.prepare())
            return false

        localCalendar().migrateLegacyData()

        if (isLegacy) {
            journal = JournalEntryManager(httpClient.okHttpClient, remote, localCalendar().name!!)
        }
        return true
    }

    @Throws(LocalStorageException::class)
    override fun prepareDirty() {
        super.prepareDirty()

        localCalendar().processDirtyExceptions()
    }


    // helpers

    private fun localCalendar(): LocalCalendar {
        return localCollection as LocalCalendar
    }

    private fun parseFirstEvent(ics: String): AssociatedEvents? {
        val events = ItemParsing.parseEvents(ics)
        if (events.isEmpty()) {
            Logger.log.warning("Received VCard without data, ignoring")
            return null
        } else if (events.size > 1) {
            Logger.log.warning("Received multiple VCALs, using first one")
        }
        return events[0]
    }

    override fun processItem(item: Item) {
        val local = localCollection!!.findByFilename(item.uid)

        if (!item.isDeleted) {
            val event = parseFirstEvent(String(item.content)) ?: return
            processEvent(event, local, item.uid, item.etag)
        } else {
            if (local != null) {
                Logger.log.info("Removing local record #" + local.id + " which has been deleted on the server")
                local.delete()
            } else {
                Logger.log.warning("Tried deleting a non-existent record: " + item.uid)
            }
        }
    }

    @Throws(IOException::class, LocalStorageException::class, InvalidICalendarException::class)
    override fun processSyncEntryImpl(cEntry: SyncEntry) {
        val event = parseFirstEvent(cEntry.content) ?: return
        val uid = event.uid
        val local = uid?.let { localCollection!!.findByUid(it) }

        if (cEntry.isAction(SyncEntry.Actions.ADD) || cEntry.isAction(SyncEntry.Actions.CHANGE)) {
            processEvent(event, local, uid, uid)
        } else {
            if (local != null) {
                Logger.log.info("Removing local record #" + local.id + " which has been deleted on the server")
                local.delete()
            } else {
                Logger.log.warning("Tried deleting a non-existent record: $uid")
            }
        }
    }

    @Throws(LocalStorageException::class, IOException::class)
    override fun prepareLocal() {
        super.prepareLocal()

        createInviteAttendeesNotification()
    }

    private fun createInviteAttendeesNotification() {
        for (local in localDirty) {
            val icsContent = local.content
            val event = parseFirstEvent(icsContent)?.main ?: continue
            val attendees = event.getProperties<Attendee>(Property.ATTENDEE)
            val organizer = event.getProperty<Organizer>(Property.ORGANIZER).getOrNull()

            if (attendees.isEmpty() || !organizer?.value?.replace("mailto:", "").equals(account.name)) {
                continue
            }
            createInviteAttendeesNotification(event, icsContent)
        }
    }

    private fun createInviteAttendeesNotification(event: VEvent, icsContent: String) {
        val summary = event.getProperty<Property>(Property.SUMMARY).getOrNull()?.value
        val intent = EventEmailInvitation(context, account).createIntent(event, icsContent)
        if (intent != null) {
            val notificationHelper = SyncNotification(context, icsContent, event.hashCode())
            notificationHelper.notify(
                    context.getString(
                            R.string.sync_calendar_attendees_notification_title, summary),
                    context.getString(R.string.sync_calendar_attendees_notification_content), null,
                    intent,
                    R.drawable.ic_email_black)
        }
    }

    private fun processEvent(newData: AssociatedEvents, localEvent: LocalEvent?, fileName: String?, eTag: String?) {
        val uid = newData.uid
        if (localEvent != null) {
            Logger.log.info("Updating $uid in local calendar")
            localCalendar().update(localEvent, newData, fileName, eTag)
            syncResult.stats.numUpdates++
        } else {
            Logger.log.info("Adding $uid to local calendar")
            localCalendar().add(newData, fileName, eTag)
            syncResult.stats.numInserts++
        }
    }
}
