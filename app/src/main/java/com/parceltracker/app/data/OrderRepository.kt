package com.parceltracker.app.data

import kotlinx.coroutines.flow.Flow
import java.time.LocalDate
import java.util.Locale
import java.util.UUID

class OrderRepository(private val dao: OrderDao) {

    enum class MergeResult { IGNORED, INSERTED, UPDATED }

    fun observeOrders(): Flow<List<DeliveryOrder>> = dao.observeAll()

    suspend fun addManual(draft: OrderDraft): DeliveryOrder {
        val now = System.currentTimeMillis()
        val order = DeliveryOrder(
            id = "manual-${UUID.randomUUID()}",
            merchant = draft.merchant.trim().ifBlank { "Unknown store" },
            itemName = draft.itemName.trim().ifBlank { "Delivery" },
            orderNumber = draft.orderNumber?.trim()?.takeIf { it.isNotBlank() },
            promisedEpochDay = draft.promisedDate?.toEpochDay(),
            status = draft.status,
            emailEpochMillis = now,
            emailSubject = "Added manually",
            snippet = "",
            notes = draft.notes?.trim()?.takeIf { it.isNotBlank() },
            source = "MANUAL",
            isManual = true,
            isEdited = true,
            createdAt = now,
            updatedAt = now,
        )
        dao.upsert(order)
        return order
    }

    suspend fun updateFromEditor(order: DeliveryOrder, draft: OrderDraft): DeliveryOrder {
        val updated = order.copy(
            merchant = draft.merchant.trim().ifBlank { order.merchant },
            itemName = draft.itemName.trim().ifBlank { order.itemName },
            orderNumber = draft.orderNumber?.trim()?.takeIf { it.isNotBlank() },
            promisedEpochDay = draft.promisedDate?.toEpochDay(),
            status = draft.status,
            notes = draft.notes?.trim()?.takeIf { it.isNotBlank() },
            isEdited = true,
            updatedAt = System.currentTimeMillis(),
        )
        dao.update(updated)
        return updated
    }

    suspend fun markDelivered(order: DeliveryOrder) {
        dao.update(
            order.copy(
                status = OrderStatus.DELIVERED,
                promisedEpochDay = LocalDate.now().toEpochDay(),
                updatedAt = System.currentTimeMillis(),
            ),
        )
    }

    suspend fun restore(order: DeliveryOrder) {
        dao.update(order.copy(updatedAt = System.currentTimeMillis()))
    }

    suspend fun delete(order: DeliveryOrder) {
        dao.deleteById(order.id)
    }

    suspend fun mergeGmail(
        parsed: OrderEmailParser.ParsedOrder,
        messageId: String,
        threadId: String,
        receivedEpochMillis: Long,
        source: String = "GMAIL",
        fallbackItem: String? = null,
    ): MergeResult {
        val effectiveItem = parsed.itemName?.takeIf { it.isNotBlank() }
            ?: fallbackItem?.takeIf { it.isNotBlank() }
            ?: fallbackItemName(parsed)

        var existing = parsed.orderNumber
            ?.let { dao.findByReference(it) }
            ?: parsed.trackingNumber?.let { dao.findByReference(it) }
            ?: threadId.takeIf { it.isNotBlank() }?.let { dao.findByThreadId(it) }

        if (existing == null) {
            existing = OrderDuplicateMatcher.find(
                parsed = parsed,
                source = source,
                itemName = effectiveItem,
                receivedEpochMillis = receivedEpochMillis,
                candidates = dao.findAllImported(),
            )
        }

        val now = System.currentTimeMillis()

        if (existing == null) {
            if (parsed.promisedDate == null &&
                parsed.orderNumber == null &&
                parsed.status != OrderStatus.DELIVERED &&
                parsed.status != OrderStatus.CANCELLED
            ) {
                return MergeResult.IGNORED
            }

            val date = when {
                parsed.status == OrderStatus.DELIVERED -> parsed.promisedDate ?: parsed.emailDate
                else -> parsed.promisedDate
            }

            val order = DeliveryOrder(
                id = messageId,
                threadId = threadId,
                merchant = parsed.merchant,
                itemName = effectiveItem,
                orderNumber = parsed.orderNumber,
                trackingNumber = parsed.trackingNumber,
                carrier = parsed.carrier,
                promisedEpochDay = date?.toEpochDay(),
                status = parsed.status,
                emailEpochMillis = receivedEpochMillis,
                emailSubject = parsed.emailSubject,
                snippet = parsed.snippet,
                source = source,
                createdAt = now,
                updatedAt = now,
            )
            dao.upsert(order)
            return MergeResult.INSERTED
        }

        val newerEmail = receivedEpochMillis >= existing.emailEpochMillis
        val mergedStatus = mergeStatus(existing.status, parsed.status, newerEmail)

        val mergedDate = when {
            existing.isEdited -> existing.promisedEpochDay
            mergedStatus == OrderStatus.DELIVERED ->
                (parsed.promisedDate ?: parsed.emailDate).toEpochDay()
            parsed.promisedDate != null -> parsed.promisedDate.toEpochDay()
            else -> existing.promisedEpochDay
        }

        val updated = existing.copy(
            merchant = existing.merchant,
            itemName = if (existing.isEdited) {
                existing.itemName
            } else {
                parsed.itemName ?: existing.itemName
            },
            orderNumber = existing.orderNumber ?: parsed.orderNumber,
            trackingNumber = parsed.trackingNumber ?: existing.trackingNumber,
            carrier = parsed.carrier ?: existing.carrier,
            promisedEpochDay = mergedDate,
            status = mergedStatus,
            emailEpochMillis = maxOf(existing.emailEpochMillis, receivedEpochMillis),
            emailSubject = if (newerEmail) parsed.emailSubject else existing.emailSubject,
            snippet = if (newerEmail) parsed.snippet else existing.snippet,
            updatedAt = now,
        )

        if (updated == existing) return MergeResult.IGNORED
        dao.update(updated)
        return MergeResult.UPDATED
    }

    private fun mergeStatus(
        current: OrderStatus,
        incoming: OrderStatus,
        newerEmail: Boolean,
    ): OrderStatus {
        // Terminal states stick. A cancellation/return can override delivery.
        if (current == OrderStatus.CANCELLED) return OrderStatus.CANCELLED
        if (current == OrderStatus.RETURNED) return OrderStatus.RETURNED
        if (incoming == OrderStatus.CANCELLED || incoming == OrderStatus.RETURNED) {
            return incoming
        }
        if (incoming == OrderStatus.DELIVERED) return OrderStatus.DELIVERED
        if (current == OrderStatus.DELIVERED) return OrderStatus.DELIVERED

        // For live states, the latest email wins: out for delivery -> failed ->
        // ready for pickup -> out for delivery again all need to be reflected.
        return if (newerEmail) incoming else current
    }

    private fun fallbackItemName(parsed: OrderEmailParser.ParsedOrder): String {
        var value = parsed.emailSubject
            .replace(Regex("(?i)^\\s*(re|fwd?):\\s*"), "")
            .replace(
                Regex("(?i)\\b(?:has been|was|is|will be) (?:shipped|delivered|dispatched)\\b.*$"),
                "",
            )
            .replace(
                Regex("(?i)\\b(?:shipped|delivered|dispatched|out for delivery)\\s*[:\\-–]?\\s*"),
                "",
            )
            .replace(
                Regex("(?i)^(?:your\\s+)?(?:amazon(?:\\.[a-z]+)?\\s+)?order\\s+(?:confirmation|confirmed|update|details|number)\\s*[:\\-–]?\\s*"),
                "",
            )
            .replace(Regex("(?i)^(?:ordered|order\\s+placed)\\s*[:#\\-–]?\\s*"), "")
            .replace(Regex("(?i)^order\\s*[:#\\-–]\\s*"), "")
            .trim()

        if (value.lowercase(Locale.ENGLISH) in setOf("your order", "order", "order confirmed", "confirmation")) {
            value = ""
        }
        return value.ifBlank { "Order from ${parsed.merchant}" }.take(100)
    }
}
