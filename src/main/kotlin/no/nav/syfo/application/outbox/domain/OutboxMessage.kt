package no.nav.syfo.application.outbox.domain

import java.time.Instant
import java.util.UUID

/**
 * Command for enqueuing one domain event. [dedupKey] and [externalRef] must be opaque identifiers,
 * and [payload] must hold only the minimum data the handler needs. Never store personal
 * identifiers, organization numbers, names, answers or free text here.
 */
data class NewOutboxMessage(
    val messageType: OutboxMessageType,
    val dedupKey: String,
    val externalRef: String,
    val payload: String,
    val availableAt: Instant,
    val uuid: UUID = UUID.randomUUID(),
) {
    init {
        require(dedupKey.isNotBlank()) { "dedupKey must not be blank" }
        require(externalRef.isNotBlank()) { "externalRef must not be blank" }
        require(payload.isNotBlank()) { "payload must not be blank" }
    }
}

/** Implemented by an adapter-owned enum whose [value] is the stable database contract. */
interface OutboxMessageType {
    val value: String
}

enum class OutboxStatus {
    READY,
    CLAIMED,
    SENT,
    CANCELLED,
}
