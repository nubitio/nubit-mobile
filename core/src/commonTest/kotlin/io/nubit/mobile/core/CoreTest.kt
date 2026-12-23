package io.nubit.mobile.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.datetime.LocalDate

class CoreTest {
    @Test
    fun moneyIsReadWithoutLosingCents() {
        assertEquals(Money(269000), Money.parse("2690"))
        assertEquals(Money(269050), Money.parse("2690.5"))
        assertEquals(Money(101), Money.parse("1.005"))
        assertEquals(Money(-101), Money.parse("-1.005"))
        assertEquals(Money(200), Money.parse("1.999"))
        listOf("", "abc", "1,50", "1.", "1e3").forEach { assertNull(Money.parse(it), it) }
    }

    @Test
    fun moneyIsWrittenAsTillsDo() {
        assertEquals("S/ 2,690.00", Money(269000).format())
        assertEquals("S/ 1,234,567.89", Money(123456789).format())
        assertEquals("S/ 0.05", Money(5).format())
        assertEquals("S/ -0.05", Money(-5).format())
        assertEquals("-1234.50", Money(-123450).toDecimal())
        assertEquals("S/ 999.99", Money(99999).format())
    }

    @Test
    fun theBusinessDayIsLimas() {
        val calendar = BusinessCalendar()
        assertEquals(LocalDate(2026, 12, 21), calendar.dayOf(Instant.parse("2026-12-22T04:59:59Z")))
        assertEquals(LocalDate(2026, 12, 22), calendar.dayOf(Instant.parse("2026-12-22T05:00:00Z")))
    }

    @Test
    fun permissionsAllowEverythingUntilKnown() {
        assertTrue(Permissions.Unknown.can("sales.void"))
        assertTrue(Permissions.of(listOf("*")).can("sales.void"))
        val cashier = Permissions.of(listOf("sales.create"))
        assertTrue(cashier.canAny("sales.void", "sales.create"))
        assertFalse(cashier.can("sales.void"))
        assertFalse(Permissions.of(emptyList()).can("sales.void"))
        assertEquals(cashier, Permissions.of(cashier.toList()))
    }

    @Test
    fun serverErrorsKeepTheirWords() {
        val invalid = ApiError.fromResponse(
            422,
            """{"detail":"dni: inválido","violations":[{"propertyPath":"dni","message":"inválido"}]}""",
        )
        assertEquals(ApiError.Invalid("dni: inválido", listOf(Violation("dni", "inválido"))), invalid)
        assertEquals(ApiError.PaymentRequired("Prueba vencida"), ApiError.fromResponse(402, """{"message":"Prueba vencida"}"""))
        assertEquals(ApiError.Http(502, null), ApiError.fromResponse(502, "<html>Bad gateway</html>"))
        assertIs<ApiError.Forbidden>(ApiError.fromResponse(403, "[]"))
    }
}
