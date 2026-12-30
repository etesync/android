package com.etesync.syncadapter.syncadapter

import at.bitfire.synctools.icalendar.AssociatedComponents
import com.etesync.syncadapter.resource.ItemParsing
import com.etesync.syncadapter.resource.uid
import net.fortuna.ical4j.model.Parameter
import net.fortuna.ical4j.model.Property
import net.fortuna.ical4j.model.component.CalendarComponent
import net.fortuna.ical4j.model.component.VEvent
import net.fortuna.ical4j.model.component.VToDo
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

    /** The main component's properties as `NAME;PARAM=value:value` lines, keeping only [PARAMETERS], without [except]. */
    fun propertyLines(except: Set<String>): List<String> =
            main.propertyList.all
                    .filterNot { except.contains(it.name.uppercase()) }
                    .map { property ->
                        val params = PARAMETERS.mapNotNull { name ->
                            property.getParameter<Parameter>(name).getOrNull()?.let { ";$name=${it.value}" }
                        }
                        "${property.name.uppercase()}${params.joinToString("")}:${property.value}"
                    }
                    .sorted()

    val alarmTriggers: List<String> =
            when (main) {
                is VEvent -> main.alarms
                is VToDo -> main.alarms
                else -> emptyList()
            }.mapNotNull { it.getProperty<Property>(Property.TRIGGER).getOrNull()?.value }.sorted()

    companion object {
        private val PARAMETERS = listOf(Parameter.TZID, Parameter.VALUE, Parameter.CN, Parameter.PARTSTAT, Parameter.ROLE)

        fun events(ics: String) = ItemParsing.parseEvents(ics).map { ParsedItem(it) }
        fun tasks(ics: String) = ItemParsing.parseTasks(ics).map { ParsedItem(it) }

        private fun CalendarComponent.text(name: String): String? =
                getProperty<Property>(name).getOrNull()?.value

        private fun CalendarComponent.zoneOf(name: String): String? =
                getProperty<Property>(name).getOrNull()?.getParameter<TzId>(Parameter.TZID)?.getOrNull()?.value
    }
}
