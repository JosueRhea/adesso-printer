package com.btprinter.sample

import com.btprinter.EscPos
import com.btprinter.EscPos.Align
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Print layouts to copy from. All names and prices are made up. */
object Samples {
    private class Item(val qty: Int, val name: String, price: String) { val total: BigDecimal = BigDecimal(price) * qty.toBigDecimal() }
    private fun money(v: BigDecimal) = String.format(Locale.US, "$%,.2f", v)
    private fun now(): String = LocalDateTime.now().format(DateTimeFormatter.ofPattern("MM/dd/yyyy h:mm a", Locale.US))

    fun text(s: String): EscPos = EscPos().align(Align.CENTER).size(2, 2).apply { s.lines().forEach { line(it) } }.size().feed()

    fun receipt(): EscPos {
        val items = listOf(Item(2, "Coffee, large", "4.50"), Item(1, "Turkey sandwich", "9.95"), Item(1, "Jalapeño soup", "6.75"))
        val subtotal = items.fold(BigDecimal.ZERO) { a, i -> a + i.total }
        val tax = (subtotal * BigDecimal("0.07")).setScale(2, RoundingMode.HALF_UP)
        return EscPos().apply {
            align(Align.CENTER).size(2, 2).line("YOUR STORE").size()
            line("123 Example Street").bold(true).line("*** SAMPLE RECEIPT ***").bold(false).line()
            align(Align.LEFT).row("Receipt #: SAMPLE-0001", now()).divider('=')
            items.forEach { row("${it.qty} x ${it.name}", money(it.total)) }
            divider().row("Subtotal", money(subtotal)).row("Tax (7%)", money(tax)).divider('=')
            bold(true).size(1, 2).row("TOTAL", money(subtotal + tax)).size().bold(false).line()
            align(Align.CENTER).qr("SAMPLE-0001").line("Thank you!").feed()
        }
    }

    fun kitchenTicket(): EscPos = EscPos().apply {
        align(Align.CENTER).line("*** SAMPLE KITCHEN TICKET ***").size(2, 2).line("TABLE 5").size()
        align(Align.LEFT).row("Order #102", now()).divider('=')
        size(2, 2).line("1 Cheeseburger").size(1, 2).bold(true).line("   >> NO ONION").bold(false)
        size(2, 2).line("1 Fish tacos").line("2 French fries").size().divider('=').feed()
    }
}
