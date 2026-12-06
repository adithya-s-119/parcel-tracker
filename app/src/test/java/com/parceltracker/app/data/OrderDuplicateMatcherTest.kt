package com.parceltracker.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate

class OrderDuplicateMatcherTest {

    private val day = LocalDate.of(2026, 11, 21)
    private val smsBody =
        "Dear user(8547260398) your order is out for delivery today. assigned to " +
            "Track live status Click bit.ly/4jtu71D at Time -, of Vehicle - Pickmycar"
    private val smsBodyFallback = smsBody.take(90)

    @Test
    fun `matches the same SMS delivered twice within a few seconds`() {
        val parsed = OrderEmailParser.parseSms(
            address = "AX-ADMPMC-S",
            body = smsBody,
            receivedDate = day,
        )!!.copy(merchant = "AX-ADMPMC-S")
        val existing = DeliveryOrder(
            id = "sms-first",
            merchant = "AX-ADMPMC-S",
            itemName = smsBodyFallback,
            promisedEpochDay = day.toEpochDay(),
            status = OrderStatus.OUT_FOR_DELIVERY,
            emailEpochMillis = 1_000_000L,
            emailSubject = parsed.emailSubject,
            source = "SMS",
        )

        val match = OrderDuplicateMatcher.find(
            parsed = parsed,
            source = "SMS",
            itemName = smsBodyFallback,
            receivedEpochMillis = 1_003_453L,
            candidates = listOf(existing),
        )

        assertNotNull(match)
        assertEquals("sms-first", match?.id)
    }

    @Test
    fun `does not merge the same template an hour later`() {
        val parsed = OrderEmailParser.parseSms(
            address = "AX-ADMPMC-S",
            body = smsBody,
            receivedDate = day,
        )!!.copy(merchant = "AX-ADMPMC-S")
        val existing = DeliveryOrder(
            id = "sms-first",
            merchant = "AX-ADMPMC-S",
            itemName = smsBodyFallback,
            promisedEpochDay = day.toEpochDay(),
            status = OrderStatus.OUT_FOR_DELIVERY,
            emailEpochMillis = 1_000_000L,
            emailSubject = parsed.emailSubject,
            source = "SMS",
        )

        val match = OrderDuplicateMatcher.find(
            parsed = parsed,
            source = "SMS",
            itemName = smsBodyFallback,
            receivedEpochMillis = 1_000_000L + 60L * 60L * 1000L,
            candidates = listOf(existing),
        )

        assertNull(match)
    }

    @Test
    fun `matches an SMS update to the same Gmail order`() {
        val item = "TP-link UE330 USB 3.0 3-Port Hub & Gigabit Ethernet Adapter"
        val parsed = OrderEmailParser.parseSms(
            address = "AD-AMAZON",
            body = "Your Amazon order $item is out for delivery today.",
            receivedDate = day,
        )!!.copy(merchant = "Amazon", itemName = item, promisedDate = day)
        val existing = DeliveryOrder(
            id = "gmail-first",
            merchant = "Amazon",
            itemName = item,
            promisedEpochDay = day.toEpochDay(),
            status = OrderStatus.SHIPPED,
            emailEpochMillis = 900_000L,
            emailSubject = "Shipped: \"TP-link UE330...\"",
            source = "IMAP",
        )

        val match = OrderDuplicateMatcher.find(
            parsed = parsed,
            source = "SMS",
            itemName = item,
            receivedEpochMillis = 1_000_000L,
            candidates = listOf(existing),
        )

        assertNotNull(match)
        assertEquals("gmail-first", match?.id)
    }

    @Test
    fun `does not merge different products on the same day`() {
        val item = "TP-link UE330 USB 3.0 3-Port Hub & Gigabit Ethernet Adapter"
        val parsed = OrderEmailParser.parseSms(
            address = "AD-AMAZON",
            body = "Your Amazon order $item is out for delivery today.",
            receivedDate = day,
        )!!.copy(merchant = "Amazon", itemName = item, promisedDate = day)
        val existing = DeliveryOrder(
            id = "gmail-first",
            merchant = "Amazon",
            itemName = "Havells 4 Way Extension Board With Surge & Spike Protection",
            promisedEpochDay = day.toEpochDay(),
            status = OrderStatus.SHIPPED,
            emailEpochMillis = 900_000L,
            emailSubject = "Shipped: \"Havells 4 Way...\"",
            source = "IMAP",
        )

        val match = OrderDuplicateMatcher.find(
            parsed = parsed,
            source = "SMS",
            itemName = item,
            receivedEpochMillis = 1_000_000L,
            candidates = listOf(existing),
        )

        assertNull(match)
    }
}
