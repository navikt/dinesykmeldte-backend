package no.nav.syfo.application.outbox

import no.nav.syfo.application.outbox.domain.ClaimedOutboxMessage
import no.nav.syfo.application.outbox.domain.OutboxMessageType
import no.nav.syfo.application.outbox.domain.OutboxStatus
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

class MutableClock(
    var now: Instant,
) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId?): Clock = this

    override fun instant(): Instant = now

    fun advance(duration: Duration) {
        now = now.plus(duration)
    }
}

enum class TestMessageType(
    override val value: String,
) : OutboxMessageType {
    TEST("TEST_MESSAGE"),
}

data class FakeOutboxRow(
    val uuid: UUID,
    val messageType: String,
    val createdAt: Instant,
    val availableAt: Instant,
    val status: OutboxStatus = OutboxStatus.READY,
    val failureCount: Int = 0,
    val claimToken: UUID? = null,
    val leaseUntil: Instant? = null,
    val completedAt: Instant? = null,
    val cancellationReason: String? = null,
)

/** In-memory stand-in with the same claim and compare-and-set rules as the Exposed repository. */
class FakeOutboxRepository : OutboxRepository {
    val rows = linkedMapOf<UUID, FakeOutboxRow>()

    fun add(
        availableAt: Instant,
        uuid: UUID = UUID.randomUUID(),
    ): UUID {
        rows[uuid] = FakeOutboxRow(uuid, TestMessageType.TEST.value, availableAt, availableAt)
        return uuid
    }

    fun row(uuid: UUID): FakeOutboxRow = rows.getValue(uuid)

    override suspend fun claim(
        messageType: OutboxMessageType,
        now: Instant,
        limit: Int,
        leaseDuration: Duration,
    ): List<ClaimedOutboxMessage> {
        val token = UUID.randomUUID()
        val leaseUntil = now.plus(leaseDuration)
        return rows.values
            .filter { it.messageType == messageType.value && it.isClaimable(now) }
            .sortedWith(compareBy({ it.availableAt }, { it.createdAt }, { it.uuid }))
            .take(limit)
            .map { row ->
                val claimed =
                    row.copy(
                        status = OutboxStatus.CLAIMED,
                        claimToken = token,
                        leaseUntil = leaseUntil,
                    )
                rows[row.uuid] = claimed
                ClaimedOutboxMessage(
                    uuid = row.uuid,
                    messageType = messageType,
                    dedupKey = row.uuid.toString(),
                    externalRef = row.uuid.toString(),
                    payload = "{}",
                    failureCount = row.failureCount,
                    claimToken = token,
                    leaseUntil = leaseUntil,
                )
            }
    }

    override suspend fun isClaimHeld(
        uuid: UUID,
        claimToken: UUID,
        requiredLeaseUntil: Instant,
    ): Boolean =
        rows[uuid]?.let { it.holds(claimToken) && it.leaseUntil!! >= requiredLeaseUntil } ?: false

    override suspend fun markSent(
        uuid: UUID,
        claimToken: UUID,
        completedAt: Instant,
    ): Boolean =
        transition(uuid, claimToken) {
            it.copy(status = OutboxStatus.SENT, completedAt = completedAt)
        }

    override suspend fun markCancelled(
        uuid: UUID,
        claimToken: UUID,
        reason: String,
        completedAt: Instant,
    ): Boolean =
        transition(uuid, claimToken) {
            it.copy(
                status = OutboxStatus.CANCELLED,
                completedAt = completedAt,
                cancellationReason = reason,
            )
        }

    override suspend fun defer(
        uuid: UUID,
        claimToken: UUID,
        until: Instant,
    ): Boolean =
        transition(uuid, claimToken) {
            it.copy(status = OutboxStatus.READY, availableAt = until)
        }

    override suspend fun recordFailure(
        uuid: UUID,
        claimToken: UUID,
        failedAt: Instant,
        retryAt: Instant,
    ): Boolean =
        transition(uuid, claimToken) {
            it.copy(
                status = OutboxStatus.READY,
                availableAt = retryAt,
                failureCount = it.failureCount + 1,
            )
        }

    override suspend fun queueSnapshot(
        messageType: OutboxMessageType,
        now: Instant,
    ): OutboxQueueSnapshot {
        val due = rows.values.filter { it.status == OutboxStatus.READY && it.availableAt <= now }
        return OutboxQueueSnapshot(
            dueReadyCount = due.size.toLong(),
            oldestDueAt = due.minOfOrNull { it.availableAt },
            expiredClaimCount =
                rows.values
                    .count { it.status == OutboxStatus.CLAIMED && it.leaseUntil!! <= now }
                    .toLong(),
            retryingCount =
                rows.values
                    .count { it.status.isPending() && it.failureCount > 0 }
                    .toLong(),
        )
    }

    override suspend fun deleteCompleted(
        messageType: OutboxMessageType,
        completedBefore: Instant,
        batchSize: Int,
    ): Int {
        val deletable =
            rows.values
                .filter { it.messageType == messageType.value }
                .filter { it.completedAt != null && it.completedAt <= completedBefore }
                .take(batchSize)
        deletable.forEach { rows.remove(it.uuid) }
        return deletable.size
    }

    private fun transition(
        uuid: UUID,
        claimToken: UUID,
        change: (FakeOutboxRow) -> FakeOutboxRow,
    ): Boolean {
        val row = rows[uuid]?.takeIf { it.holds(claimToken) } ?: return false
        rows[uuid] = change(row).copy(claimToken = null, leaseUntil = null)
        return true
    }

    private fun FakeOutboxRow.holds(token: UUID) =
        status == OutboxStatus.CLAIMED && claimToken == token

    private fun FakeOutboxRow.isClaimable(now: Instant) =
        (status == OutboxStatus.READY && availableAt <= now) ||
            (status == OutboxStatus.CLAIMED && leaseUntil!! <= now)

    private fun OutboxStatus.isPending() =
        this == OutboxStatus.READY || this == OutboxStatus.CLAIMED
}

/** Handler whose behavior per attempt is set by the test. */
class ScriptedHandler(
    override val attemptTimeout: Duration = Duration.ofSeconds(10),
    private val onAttempt: suspend (OutboxAttempt) -> OutboxResult = { OutboxResult.Sent },
) : OutboxMessageHandler {
    val attempts = mutableListOf<OutboxAttempt>()

    override val messageType = TestMessageType.TEST
    override val retryPolicy = ExponentialOutboxRetryPolicy(randomDouble = { 0.0 })

    override suspend fun handle(attempt: OutboxAttempt): OutboxResult {
        attempts += attempt
        return onAttempt(attempt)
    }
}
