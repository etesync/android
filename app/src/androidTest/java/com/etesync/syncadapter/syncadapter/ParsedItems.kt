package com.etesync.syncadapter.syncadapter

import at.bitfire.synctools.icalendar.AssociatedComponents
import com.etesync.syncadapter.resource.ItemParsing
import com.etesync.syncadapter.resource.uid
import net.fortuna.ical4j.model.Parameter
import net.fortuna.ical4j.model.Property
import net.fortuna.ical4j.model.component.CalendarComponent
import net.fortuna.ical4j.model.parameter.TzId
import kotlin.jvm.optionals.getOrNull

/** What the tests check of an event or task, read from its iCalendar components. */
class ParsedItem(components: AssociatedComponents<out CalendarComponent>) {
    private val main: CalendarComponent = requireNotNull(components.main) { "No main component" }

    val uid: String? = components.uid
    val summary: String? = main.text(Property.SUMMARY)
    val priority: Int? = main.text(Property.PRIORITY)?.toInt()
    val dtStartZone: String? = main.zoneOf(Property.DTSTART)
    val dueZone: String? = main.zoneOf(Property.DUE)
    val rRules: List<String> = main.getProperties<Property>(Property.RRULE).map { it.value }
    val exDates: List<String> = main.getProperties<Property>(Property.EXDATE).map { it.value }
    val exceptionSummaries: List<String?> = components.exceptions.map { it.text(Property.SUMMARY) }

    fun property(name: String): String? = main.text(name)

    companion object {
        fun events(ics: String) = ItemParsing.parseEvents(ics).map { ParsedItem(it) }
        fun tasks(ics: String) = ItemParsing.parseTasks(ics).map { ParsedItem(it) }

        private fun CalendarComponent.text(name: String): String? =
                getProperty<Property>(name).getOrNull()?.value

        private fun CalendarComponent.zoneOf(name: String): String? =
                getProperty<Property>(name).getOrNull()?.getParameter<TzId>(Parameter.TZID)?.getOrNull()?.value
    }
}
