package no.nav.syfo.application.outbox

import no.nav.syfo.application.outbox.domain.ClaimedOutboxMessage
import no.nav.syfo.application.outbox.domain.OutboxMessageType
import java.time.Duration
import java.time.Instant
import java.util.UUID

data class OutboxQueueSnapshot(
    val dueReadyCount: Long,
    val oldestDueAt: Instant?,
    val expiredClaimCount: Long,
    val retryingCount: Long,
)

/**
 * Each operation runs in its own short transaction. Every transition of a claimed row is a
 * compare-and-set on status and claim token, so a stale claimant cannot overwrite a newer claim.
 */
interface OutboxRepository {
    /** Claims due READY rows and CLAIMED rows with an expired lease, under one new claim token. */
    suspend fun claim(
        messageType: OutboxMessageType,
        now: Instant,
        limit: Int,
        leaseDuration: Duration,
    ): List<ClaimedOutboxMessage>

    suspend fun isClaimHeld(
        uuid: UUID,
        claimToken: UUID,
        requiredLeaseUntil: Instant,
    ): Boolean

    suspend fun markSent(
        uuid: UUID,
        claimToken: UUID,
        completedAt: Instant,
    ): Boolean

    suspend fun markCancelled(
        uuid: UUID,
        claimToken: UUID,
        reason: String,
        completedAt: Instant,
    ): Boolean

    suspend fun defer(
        uuid: UUID,
        claimToken: UUID,
        until: Instant,
    ): Boolean

    suspend fun recordFailure(
        uuid: UUID,
        claimToken: UUID,
        failedAt: Instant,
        retryAt: Instant,
    ): Boolean

    suspend fun queueSnapshot(
        messageType: OutboxMessageType,
        now: Instant,
    ): OutboxQueueSnapshot

    /** Deletes up to [batchSize] SENT or CANCELLED rows with completed_at <= [completedBefore]. */
    suspend fun deleteCompleted(
        messageType: OutboxMessageType,
        completedBefore: Instant,
        batchSize: Int,
    ): Int
}
