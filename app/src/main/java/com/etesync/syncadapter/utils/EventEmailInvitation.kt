package com.etesync.syncadapter.utils

import android.accounts.Account
import android.content.Context
import android.content.Intent
import android.net.Uri
import at.bitfire.synctools.icalendar.DatePropertyTzMapper.normalizedDate
import at.bitfire.synctools.icalendar.isAllDay
import com.etesync.syncadapter.R
import com.etesync.syncadapter.log.Logger
import net.fortuna.ical4j.model.Property
import net.fortuna.ical4j.model.component.VEvent
import net.fortuna.ical4j.model.property.Attendee
import net.fortuna.ical4j.model.property.DateProperty
import org.acra.attachment.AcraContentProvider
import org.acra.util.IOUtils
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.Temporal
import java.util.Locale
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

class EventEmailInvitation constructor(val context: Context, val account: Account) {
    fun createIntent(event: VEvent, icsContent: String): Intent? {
        val dtStart = event.getStartDate<Temporal>().getOrNull() ?: return null
        val attendees = event.getProperties<Attendee>(Property.ATTENDEE)
        val summary = event.getProperty<Property>(Property.SUMMARY).getOrNull()?.value
        val location = event.getProperty<Property>(Property.LOCATION).getOrNull()?.value
        val intent = Intent(Intent.ACTION_SEND)
        intent.type = "text/plain"
        intent.putExtra(Intent.EXTRA_EMAIL, getEmailAddresses(attendees, false))
        val dateFormatDate = DateTimeFormatter.ofPattern("EEEE, MMM dd", Locale.US)
        intent.putExtra(Intent.EXTRA_SUBJECT,
                context.getString(R.string.sync_calendar_attendees_email_subject,
                        summary,
                        dateFormatDate.format(toZoned(dtStart))))
        intent.putExtra(Intent.EXTRA_TEXT,
                context.getString(R.string.sync_calendar_attendees_email_content,
                        summary,
                        formatEventDates(event, dtStart),
                        location ?: "",
                        formatAttendees(attendees)))
        val uri = createAttachmentFromString(context, icsContent)
        if (uri == null) {
            Logger.log.severe("Unable to create attachment from calendar event")
            return null
        }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        intent.putExtra(Intent.EXTRA_STREAM, uri)

        return intent
    }

    private fun getEmailAddresses(attendees: List<Attendee>,
                                  shouldIncludeAccount: Boolean): Array<String> {
        val attendeesEmails = ArrayList<String>(attendees.size)
        for (attendee in attendees) {
            val attendeeEmail = attendee.value.replace("mailto:", "")
            if (!shouldIncludeAccount && attendeeEmail == account.name) {
                continue
            }
            attendeesEmails.add(attendeeEmail)
        }
        return attendeesEmails.toTypedArray()
    }

    private fun formatAttendees(attendeesList: List<Attendee>): String {
        val stringBuilder = StringBuilder()
        val attendees = getEmailAddresses(attendeesList, true)
        for (attendee in attendees) {
            stringBuilder.append("\n    ").append(attendee)
        }
        return stringBuilder.toString()
    }

    private fun toZoned(date: DateProperty<*>): ZonedDateTime =
            when (val value = date.normalizedDate()) {
                is ZonedDateTime -> value
                is LocalDate -> value.atStartOfDay(ZoneOffset.UTC)
                is LocalDateTime -> value.atZone(ZoneId.systemDefault())
                is Instant -> value.atZone(ZoneOffset.UTC)
                else -> Instant.from(value).atZone(ZoneOffset.UTC)
            }

    private fun formatEventDates(event: VEvent, dtStart: DateProperty<*>): String {
        val locale = Locale.getDefault()
        val allDay = dtStart.isAllDay()
        val longDateFormat = DateTimeFormatter.ofPattern(if (allDay) "EEEE, MMM dd" else "EEEE, MMM dd @ hh:mm a", locale)
        val shortDateFormat = DateTimeFormatter.ofPattern("hh:mm a", locale)

        val startDate = toZoned(dtStart)
        val endDate = event.getEndDate<Temporal>(true).getOrNull()?.let { toZoned(it) } ?: startDate
        val tzName = DateTimeFormatter.ofPattern("z", locale).format(startDate)

        val sameDay = startDate.toLocalDate() == endDate.withZoneSameInstant(startDate.zone).toLocalDate()
        if (sameDay && allDay) {
            return longDateFormat.format(startDate)
        }
        return if (sameDay)
            String.format("%s - %s (%s)",
                    longDateFormat.format(startDate),
                    shortDateFormat.format(endDate.withZoneSameInstant(startDate.zone)),
                    tzName)
        else
            String.format("%s - %s (%s)", longDateFormat.format(startDate), longDateFormat.format(endDate.withZoneSameInstant(startDate.zone)), tzName)
    }

    private fun createAttachmentFromString(context: Context, content: String): Uri? {
        val name = UUID.randomUUID().toString()
        val parentDir = File(context.cacheDir, name)
        parentDir.mkdirs()
        val cache = File(parentDir, "invite.ics")
        try {
            IOUtils.writeStringToFile(cache, content)
            return AcraContentProvider.getUriForFile(context, cache)
        } catch (e: IOException) {
            e.printStackTrace()
        }

        return null
    }
}