package no.nav.syfo.application.outbox.db

import no.nav.syfo.application.outbox.OutboxQueueSnapshot
import no.nav.syfo.application.outbox.domain.ClaimedOutboxMessage
import no.nav.syfo.application.outbox.domain.NewOutboxMessage
import no.nav.syfo.application.outbox.domain.OutboxMessageType
import no.nav.syfo.application.outbox.domain.OutboxStatus
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.java.javaUUID
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.min
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.core.statements.UpdateStatement
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.javatime.timestampWithTimeZone
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.json.jsonb
import java.sql.Connection
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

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
    val failureCount = integer("failure_count").default(0)
    val lastFailureAt = timestampWithTimeZone("last_failure_at").nullable()
    val createdAt = timestampWithTimeZone("created_at").databaseGenerated()
    val completedAt = timestampWithTimeZone("completed_at").nullable()
    val cancellationReason = text("cancellation_reason").nullable()

    override val primaryKey = PrimaryKey(uuid)
}

private val pendingStatuses = listOf(OutboxStatus.READY.name, OutboxStatus.CLAIMED.name)

private val skipLocked =
    ForUpdateOption.PostgreSQL.ForUpdate(ForUpdateOption.PostgreSQL.MODE.SKIP_LOCKED)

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

/**
 * Claims due READY rows and expired claims with `FOR UPDATE SKIP LOCKED`, so concurrent pods get
 * disjoint rows. The caller must commit before doing any work on the returned rows.
 */
fun JdbcTransaction.claimOutboxMessages(
    messageType: OutboxMessageType,
    now: Instant,
    limit: Int,
    leaseDuration: Duration,
): List<ClaimedOutboxMessage> {
    require(limit > 0) { "limit must be greater than zero" }
    val nowAtUtc = now.atUtcOffset()
    val candidates =
        OutboxTable
            .selectAll()
            .where {
                (OutboxTable.messageType eq messageType.value) and
                    (
                        (
                            (OutboxTable.status eq OutboxStatus.READY.name) and
                                (OutboxTable.availableAt lessEq nowAtUtc)
                        ) or
                            (
                                (OutboxTable.status eq OutboxStatus.CLAIMED.name) and
                                    (OutboxTable.leaseUntil lessEq nowAtUtc)
                            )
                    )
            }.orderBy(
                OutboxTable.availableAt to SortOrder.ASC,
                OutboxTable.createdAt to SortOrder.ASC,
                OutboxTable.uuid to SortOrder.ASC,
            ).limit(limit)
            .forUpdate(skipLocked)
            .toList()
    if (candidates.isEmpty()) return emptyList()

    val token = UUID.randomUUID()
    val leaseUntil = now.plus(leaseDuration)
    val ids = candidates.map { it[OutboxTable.uuid] }
    val updated =
        OutboxTable.update({ OutboxTable.uuid inList ids }) {
            it[status] = OutboxStatus.CLAIMED.name
            it[claimToken] = token
            it[OutboxTable.leaseUntil] = leaseUntil.atUtcOffset()
        }
    check(updated == candidates.size) { "Claimed $updated of ${candidates.size} locked rows" }

    return candidates.map {
        ClaimedOutboxMessage(
            uuid = it[OutboxTable.uuid],
            messageType = messageType,
            dedupKey = it[OutboxTable.dedupKey],
            externalRef = it[OutboxTable.externalRef],
            payload = it[OutboxTable.payload],
            failureCount = it[OutboxTable.failureCount],
            claimToken = token,
            leaseUntil = leaseUntil,
        )
    }
}

fun JdbcTransaction.isOutboxClaimHeld(
    uuid: UUID,
    claimToken: UUID,
    requiredLeaseUntil: Instant,
): Boolean =
    !OutboxTable
        .select(OutboxTable.uuid)
        .where {
            claimedBy(uuid, claimToken) and
                (OutboxTable.leaseUntil greaterEq requiredLeaseUntil.atUtcOffset())
        }.empty()

fun JdbcTransaction.markOutboxMessageSent(
    uuid: UUID,
    claimToken: UUID,
    completedAt: Instant,
): Boolean =
    updateClaimed(uuid, claimToken) {
        it[status] = OutboxStatus.SENT.name
        it[OutboxTable.completedAt] = completedAt.atUtcOffset()
    }

fun JdbcTransaction.markOutboxMessageCancelled(
    uuid: UUID,
    claimToken: UUID,
    reason: String,
    completedAt: Instant,
): Boolean =
    updateClaimed(uuid, claimToken) {
        it[status] = OutboxStatus.CANCELLED.name
        it[cancellationReason] = reason
        it[OutboxTable.completedAt] = completedAt.atUtcOffset()
    }

fun JdbcTransaction.deferOutboxMessage(
    uuid: UUID,
    claimToken: UUID,
    until: Instant,
): Boolean =
    updateClaimed(uuid, claimToken) {
        it[status] = OutboxStatus.READY.name
        it[availableAt] = until.atUtcOffset()
    }

fun JdbcTransaction.recordOutboxMessageFailure(
    uuid: UUID,
    claimToken: UUID,
    failedAt: Instant,
    retryAt: Instant,
): Boolean =
    updateClaimed(uuid, claimToken) {
        it[status] = OutboxStatus.READY.name
        it[failureCount] = failureCount + 1
        it[lastFailureAt] = failedAt.atUtcOffset()
        it[availableAt] = retryAt.atUtcOffset()
    }

fun JdbcTransaction.readOutboxQueueSnapshot(
    messageType: OutboxMessageType,
    now: Instant,
): OutboxQueueSnapshot {
    val nowAtUtc = now.atUtcOffset()
    val ofType = OutboxTable.messageType eq messageType.value
    val due =
        ofType and (OutboxTable.status eq OutboxStatus.READY.name) and
            (OutboxTable.availableAt lessEq nowAtUtc)
    val oldestDue = OutboxTable.availableAt.min()
    return OutboxQueueSnapshot(
        dueReadyCount = OutboxTable.selectAll().where { due }.count(),
        oldestDueAt =
            OutboxTable
                .select(oldestDue)
                .where { due }
                .single()[oldestDue]
                ?.toInstant(),
        expiredClaimCount =
            OutboxTable
                .selectAll()
                .where {
                    ofType and (OutboxTable.status eq OutboxStatus.CLAIMED.name) and
                        (OutboxTable.leaseUntil lessEq nowAtUtc)
                }.count(),
        retryingCount =
            OutboxTable
                .selectAll()
                .where {
                    ofType and (OutboxTable.status inList pendingStatuses) and
                        (OutboxTable.failureCount greater 0)
                }.count(),
    )
}

/** Deletes one batch; `SKIP LOCKED` lets every pod run retention without leader election. */
fun JdbcTransaction.deleteCompletedOutboxMessages(
    messageType: OutboxMessageType,
    completedBefore: Instant,
    batchSize: Int,
): Int {
    require(batchSize > 0) { "batchSize must be greater than zero" }
    val statement =
        """
        WITH candidates AS (
            SELECT uuid
            FROM outbox
            WHERE message_type = ?
              AND status IN ('SENT', 'CANCELLED')
              AND completed_at <= ?
            ORDER BY completed_at, uuid
            LIMIT ?
            FOR UPDATE SKIP LOCKED
        )
        DELETE FROM outbox
        USING candidates
        WHERE outbox.uuid = candidates.uuid
        """.trimIndent()
    return (connection.connection as Connection).prepareStatement(statement).use {
        it.setString(1, messageType.value)
        it.setObject(2, completedBefore.atUtcOffset())
        it.setInt(3, batchSize)
        it.executeUpdate()
    }
}

private fun claimedBy(
    uuid: UUID,
    claimToken: UUID,
) = (OutboxTable.uuid eq uuid) and
    (OutboxTable.status eq OutboxStatus.CLAIMED.name) and
    (OutboxTable.claimToken eq claimToken)

/** Compare-and-set on status and claim token. Every transition also releases the claim. */
private fun JdbcTransaction.updateClaimed(
    uuid: UUID,
    claimToken: UUID,
    body: OutboxTable.(UpdateStatement) -> Unit,
): Boolean =
    OutboxTable.update({ claimedBy(uuid, claimToken) }) {
        body(it)
        it[OutboxTable.claimToken] = null
        it[leaseUntil] = null
    } == 1

private fun Instant.atUtcOffset(): OffsetDateTime = atOffset(ZoneOffset.UTC)
