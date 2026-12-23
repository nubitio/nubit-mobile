package io.nubit.mobile.core

import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

/**
 * The business day, which is Lima's whatever the phone's zone. Due dates, cash sessions and reports ask this for
 * "today" so they agree with the server.
 */
public class BusinessCalendar(
    private val clock: Clock = Clock.System,
    private val zone: TimeZone = TimeZone.of("America/Lima"),
) {
    public fun today(): LocalDate = dayOf(clock.now())

    public fun dayOf(instant: Instant): LocalDate = instant.toLocalDateTime(zone).date
}
