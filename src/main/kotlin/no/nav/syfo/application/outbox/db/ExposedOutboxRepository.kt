package no.nav.syfo.application.outbox.db

import no.nav.syfo.application.database.transaction
import no.nav.syfo.application.outbox.OutboxQueueSnapshot
import no.nav.syfo.application.outbox.OutboxRepository
import no.nav.syfo.application.outbox.domain.ClaimedOutboxMessage
import no.nav.syfo.application.outbox.domain.OutboxMessageType
import org.jetbrains.exposed.v1.jdbc.Database
import java.time.Duration
import java.time.Instant
import java.util.UUID

class ExposedOutboxRepository(
    private val database: Database,
) : OutboxRepository {
    override suspend fun claim(
        messageType: OutboxMessageType,
        now: Instant,
        limit: Int,
        leaseDuration: Duration,
    ): List<ClaimedOutboxMessage> =
        database.transaction { claimOutboxMessages(messageType, now, limit, leaseDuration) }

    override suspend fun isClaimHeld(
        uuid: UUID,
        claimToken: UUID,
        requiredLeaseUntil: Instant,
    ): Boolean = database.transaction { isOutboxClaimHeld(uuid, claimToken, requiredLeaseUntil) }

    override suspend fun markSent(
        uuid: UUID,
        claimToken: UUID,
        completedAt: Instant,
    ): Boolean = database.transaction { markOutboxMessageSent(uuid, claimToken, completedAt) }

    override suspend fun markCancelled(
        uuid: UUID,
        claimToken: UUID,
        reason: String,
        completedAt: Instant,
    ): Boolean =
        database.transaction { markOutboxMessageCancelled(uuid, claimToken, reason, completedAt) }

    override suspend fun defer(
        uuid: UUID,
        claimToken: UUID,
        until: Instant,
    ): Boolean = database.transaction { deferOutboxMessage(uuid, claimToken, until) }

    override suspend fun recordFailure(
        uuid: UUID,
        claimToken: UUID,
        failedAt: Instant,
        retryAt: Instant,
    ): Boolean =
        database.transaction { recordOutboxMessageFailure(uuid, claimToken, failedAt, retryAt) }

    override suspend fun queueSnapshot(
        messageType: OutboxMessageType,
        now: Instant,
    ): OutboxQueueSnapshot = database.transaction { readOutboxQueueSnapshot(messageType, now) }

    override suspend fun deleteCompleted(
        messageType: OutboxMessageType,
        completedBefore: Instant,
        batchSize: Int,
    ): Int =
        database.transaction {
            deleteCompletedOutboxMessages(messageType, completedBefore, batchSize)
        }
}
