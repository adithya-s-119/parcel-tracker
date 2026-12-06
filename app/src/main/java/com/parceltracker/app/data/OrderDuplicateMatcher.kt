package com.parceltracker.app.data

import java.util.Locale
import kotlin.math.abs

/**
 * Decides whether an incoming mail/text describes an order Parcel already has.
 *
 * Order numbers, tracking numbers and thread IDs are resolved first by the
 * repository. This matcher handles the remaining cases:
 *
 * - the same SMS notification delivered twice by the carrier (identical text
 *   from the same sender within a short window), and
 * - a text and an email that describe the same product and delivery date.
 */
internal object OrderDuplicateMatcher {

    private const val SAME_SOURCE_DUPLICATE_WINDOW_MS = 15L * 60L * 1000L

    fun find(
        parsed: OrderEmailParser.ParsedOrder,
        source: String,
        itemName: String,
        receivedEpochMillis: Long,
        candidates: List<DeliveryOrder>,
    ): DeliveryOrder? {
        if (candidates.isEmpty()) return null

        parsed.trackingNumber?.takeIf { it.isNotBlank() }?.let { tracking ->
            candidates.firstOrNull {
                it.trackingNumber?.equals(tracking, ignoreCase = true) == true
            }?.let { return it }
        }

        val incomingTokens = itemTokens(itemName)
        if (incomingTokens.size < 2) return null

        return candidates.firstOrNull { candidate ->
            candidate.merchant.equals(parsed.merchant, ignoreCase = true) &&
                sameProduct(incomingTokens, itemTokens(candidate.itemName)) &&
                if (candidate.source == source) {
                    sameSourceDuplicate(parsed, candidate, receivedEpochMillis)
                } else {
                    datesAreClose(
                        parsed.promisedDate?.toEpochDay(),
                        candidate.promisedEpochDay,
                    )
                }
        }
    }

    /**
     * The same message can land twice: a carrier may send one text per SIM, and
     * one email may be connected through two inboxes. Only merge when the
     * subject/template is identical and the messages arrived close together, so
     * a repeat template for a genuinely different order is left alone.
     */
    private fun sameSourceDuplicate(
        parsed: OrderEmailParser.ParsedOrder,
        candidate: DeliveryOrder,
        receivedEpochMillis: Long,
    ): Boolean {
        if (!parsed.emailSubject.equals(candidate.emailSubject, ignoreCase = true)) {
            return false
        }
        if (abs(candidate.emailEpochMillis - receivedEpochMillis) > SAME_SOURCE_DUPLICATE_WINDOW_MS) {
            return false
        }
        return parsed.promisedDate == null ||
            candidate.promisedEpochDay == null ||
            datesAreClose(parsed.promisedDate.toEpochDay(), candidate.promisedEpochDay)
    }

    private fun datesAreClose(first: Long?, second: Long?): Boolean {
        if (first == null || second == null) return false
        return abs(first - second) <= 2L
    }

    private fun sameProduct(first: Set<String>, second: Set<String>): Boolean {
        if (first.isEmpty() || second.isEmpty()) return false
        val overlap = first.intersect(second).size
        return overlap >= 2 && overlap.toDouble() / minOf(first.size, second.size) >= 0.6
    }

    private fun itemTokens(value: String?): Set<String> =
        value.orEmpty()
            .lowercase(Locale.ENGLISH)
            .replace(Regex("[^a-z0-9]+"), " ")
            .split(' ')
            .filter { it.length >= 3 && it !in GENERIC_TOKENS }
            .toSet()

    private val GENERIC_TOKENS = setOf(
        "your", "the", "and", "for", "with", "from", "has", "have", "been",
        "order", "item", "items", "product", "package", "parcel", "shipment",
        "delivery", "delivered", "shipping", "shipped", "arriving", "arrive",
        "amazon", "flipkart", "myntra", "ajio", "meesho", "nykaa", "store",
        "this", "that", "will", "today", "tomorrow", "status", "update",
    )
}
