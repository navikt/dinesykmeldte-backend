package no.nav.syfo.application.outbox.db

import no.nav.syfo.application.outbox.domain.NewOutboxMessage
import no.nav.syfo.application.outbox.domain.OutboxMessageType
import no.nav.syfo.application.outbox.domain.OutboxStatus
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.java.javaUUID
import org.jetbrains.exposed.v1.javatime.timestampWithTimeZone
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.json.jsonb
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset

internal object OutboxTable : Table("outbox") {
    val uuid = javaUUID("uuid")
    val messageType = text("message_type")
    val dedupKey = text("dedup_key")
    val externalRef = text("external_ref")
    val payload = jsonb<String>("payload", { it }, { it })
    val availableAt = timestampWithTimeZone("available_at")
    val status = text("status").default(OutboxStatus.READY.name)
    val claimToken = javaUUID("claim_token").nullable()
    val leaseUntil = timestampWithTimeZone("lease_until").nullable()
    val createdAt = timestampWithTimeZone("created_at").databaseGenerated()
    val completedAt = timestampWithTimeZone("completed_at").nullable()
    val cancellationReason = text("cancellation_reason").nullable()

    override val primaryKey = PrimaryKey(uuid)
}

private val pendingStatuses = listOf(OutboxStatus.READY.name, OutboxStatus.CLAIMED.name)

/** Returns false when a message with the same type and dedup key already exists. */
fun JdbcTransaction.enqueueOutboxMessage(message: NewOutboxMessage): Boolean =
    OutboxTable
        .insertIgnore {
            it[uuid] = message.uuid
            it[messageType] = message.messageType.value
            it[dedupKey] = message.dedupKey
            it[externalRef] = message.externalRef
            it[payload] = message.payload
            it[availableAt] = message.availableAt.atUtcOffset()
        }.insertedCount > 0

/**
 * Cancels READY and CLAIMED messages for [externalRef] and never creates a row. Clearing the claim
 * makes a worker holding the old claim token unable to complete the message afterwards.
 */
fun JdbcTransaction.cancelPendingOutboxMessages(
    messageType: OutboxMessageType,
    externalRef: String,
    reason: String,
    completedAt: Instant,
): Int =
    OutboxTable.update({
        (OutboxTable.messageType eq messageType.value) and
            (OutboxTable.externalRef eq externalRef) and
            (OutboxTable.status inList pendingStatuses)
    }) {
        it[status] = OutboxStatus.CANCELLED.name
        it[OutboxTable.completedAt] = completedAt.atUtcOffset()
        it[cancellationReason] = reason
        it[claimToken] = null
        it[leaseUntil] = null
    }

private fun Instant.atUtcOffset(): OffsetDateTime = atOffset(ZoneOffset.UTC)
