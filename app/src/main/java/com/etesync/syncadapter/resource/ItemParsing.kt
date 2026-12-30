package com.etesync.syncadapter.resource

import at.bitfire.synctools.icalendar.AssociatedComponents
import at.bitfire.synctools.icalendar.AssociatedEvents
import at.bitfire.synctools.icalendar.AssociatedTasks
import at.bitfire.synctools.icalendar.CalendarUidSplitter
import at.bitfire.synctools.icalendar.DatePropertyTzMapper.normalizedDate
import at.bitfire.synctools.icalendar.ICalendarParser
import at.bitfire.synctools.icalendar.isAllDay
import at.bitfire.synctools.mapping.contacts.Contact
import at.bitfire.synctools.mapping.contacts.ContactReader
import at.bitfire.synctools.mapping.contacts.ContactWriter
import at.bitfire.synctools.util.AndroidTimeUtils.toTimestamp
import at.bitfire.synctools.vcard.property.CustomScribes.registerCustomScribes
import com.etesync.syncadapter.Constants
import com.etesync.syncadapter.log.Logger
import ezvcard.Ezvcard
import ezvcard.VCardVersion
import ezvcard.io.text.VCardReader
import kotlinx.coroutines.runBlocking
import net.fortuna.ical4j.model.Calendar
import net.fortuna.ical4j.model.Component
import net.fortuna.ical4j.model.Property
import net.fortuna.ical4j.model.PropertyList
import net.fortuna.ical4j.model.component.CalendarComponent
import net.fortuna.ical4j.model.component.VAlarm
import net.fortuna.ical4j.model.component.VEvent
import net.fortuna.ical4j.model.component.VToDo
import net.fortuna.ical4j.model.property.Attendee
import net.fortuna.ical4j.model.property.DateProperty
import net.fortuna.ical4j.model.property.Organizer
import net.fortuna.ical4j.model.property.RecurrenceId
import net.fortuna.ical4j.model.property.Trigger
import net.fortuna.ical4j.model.property.Uid
import java.io.Reader
import java.io.StringReader
import java.io.StringWriter
import java.time.temporal.Temporal
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

object ItemParsing {

    val contactProductId = Constants.PRODID_BASE + " ez-vcard/" + Ezvcard.VERSION

    /** Parses iCalendar text into events grouped by UID, each with its exceptions. */
    fun parseEvents(ics: String): List<AssociatedEvents> =
            CalendarUidSplitter<VEvent>().associateByUid(parseWithUids(ics, Component.VEVENT), Component.VEVENT).values.toList()

    /** Parses iCalendar text into tasks grouped by UID, each with its exceptions. */
    fun parseTasks(ics: String): List<AssociatedTasks> =
            CalendarUidSplitter<VToDo>().associateByUid(parseWithUids(ics, Component.VTODO), Component.VTODO).values
                    .map { withMainTask(it) }

    /**
     * Tasks need a main component, but an item can consist of overrides (with RECURRENCE-ID) only.
     * Like ical4android, which used the first VTODO, take the first override as the task.
     */
    private fun withMainTask(tasks: AssociatedTasks): AssociatedTasks {
        if (tasks.main != null)
            return tasks
        val main = tasks.exceptions.first().copy() as VToDo
        main.getProperty<RecurrenceId<*>>(Property.RECURRENCE_ID).getOrNull()?.let { main.remove<VToDo>(it) }
        return AssociatedTasks(main, tasks.exceptions.drop(1), tasks.prodId)
    }

    /**
     * Parses iCalendar text and gives every component of the given type that has no UID a random one, as ical4android did.
     *
     * Exact duplicate properties are dropped: some clients keep adding the same one (etesync/android#209), and every
     * unknown property is a row of its own, so such an item would exceed what the provider accepts in one transaction.
     */
    private fun parseWithUids(ics: String, componentName: String): Calendar {
        val calendar = ICalendarParser().parse(StringReader(ics))
        for (component in calendar.getComponents<CalendarComponent>(componentName)) {
            if (component.getProperty<Uid>(Property.UID).isEmpty) {
                val uid = UUID.randomUUID().toString()
                Logger.log.warning("Found $componentName without UID, using a random one: $uid")
                component.add<CalendarComponent>(Uid(uid))
            }
            val properties = component.propertyList.all
            val distinct = properties.distinct()
            if (distinct.size < properties.size) {
                Logger.log.warning("Dropping ${properties.size - distinct.size} duplicate properties of $componentName")
                component.propertyList = PropertyList(distinct)
            }
        }
        return calendar
    }

    fun parseContacts(reader: Reader, downloader: Contact.Downloader? = null): List<Contact> =
            VCardReader(reader, VCardVersion.V3_0)
                    .registerCustomScribes()
                    .readAll()
                    .map { vCard -> runBlocking { ContactReader.fromVCard(vCard, downloader) } }

    fun parseContacts(vcf: String): List<Contact> = parseContacts(StringReader(vcf))

    fun writeContact(contact: Contact): String {
        val writer = StringWriter()
        ContactWriter(contact, VCardVersion.V4_0, contactProductId).writeVCard(writer)
        return writer.toString()
    }
}

/** UID shared by the main component and its exceptions */
val AssociatedComponents<*>.uid: String?
    get() = (main ?: exceptions.firstOrNull())?.getProperty<Property>(Property.UID)?.getOrNull()?.value

/** The fields shown when previewing an event or a task */
open class ComponentPreview(val component: CalendarComponent) {
    private fun text(name: String) = component.getProperty<Property>(name).getOrNull()?.value

    val summary get() = text(Property.SUMMARY)
    val location get() = text(Property.LOCATION)
    val description get() = text(Property.DESCRIPTION)
    val organizer: Organizer? get() = component.getProperty<Organizer>(Property.ORGANIZER).getOrNull()
    val attendees: List<Attendee> get() = component.getProperties(Property.ATTENDEE)
    val alarms: List<VAlarm>
        get() = when (component) {
            is VEvent -> component.alarms
            is VToDo -> component.alarms
            else -> emptyList()
        }

    protected fun DateProperty<*>.toMillis() = normalizedDate().toTimestamp()
}

class EventPreview(val event: VEvent) : ComponentPreview(event) {
    private val dtStart = event.getStartDate<Temporal>().getOrNull()

    val dtStartMillis: Long? get() = dtStart?.toMillis()
    val dtEndMillis: Long? get() = event.getEndDate<Temporal>(true).getOrNull()?.toMillis()
    val isAllDay: Boolean get() = dtStart.isAllDay()

    companion object {
        fun fromIcs(ics: String): EventPreview? =
                ItemParsing.parseEvents(ics).firstOrNull()?.let { it.main ?: it.exceptions.firstOrNull() }?.let { EventPreview(it) }
    }
}

class TaskPreview(task: VToDo) : ComponentPreview(task) {
    companion object {
        fun fromIcs(ics: String): TaskPreview? =
                ItemParsing.parseTasks(ics).firstOrNull()?.let { it.main ?: it.exceptions.firstOrNull() }?.let { TaskPreview(it) }
    }
}

val VAlarm.triggerValue: String?
    get() = getProperty<Trigger>(Property.TRIGGER).getOrNull()?.value
