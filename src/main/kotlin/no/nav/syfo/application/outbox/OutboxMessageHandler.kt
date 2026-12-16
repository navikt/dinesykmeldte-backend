package no.nav.syfo.application.outbox

import no.nav.syfo.application.outbox.domain.ClaimedOutboxMessage
import no.nav.syfo.application.outbox.domain.OutboxMessageType
import java.time.Duration
import java.time.Instant
import kotlin.random.Random

/** Domain evaluation and delivery for exactly one outbox message type. */
interface OutboxMessageHandler {
    val messageType: OutboxMessageType

    /** Upper bound for one attempt. The worker never starts one that cannot fit the lease. */
    val attemptTimeout: Duration

    val retryPolicy: OutboxRetryPolicy
        get() = ExponentialOutboxRetryPolicy()

    /**
     * Runs after the claim has committed. Every attempt for a row must use
     * [ClaimedOutboxMessage.uuid] as the idempotency key. Throwing records a technical failure
     * and schedules a retry.
     */
    suspend fun handle(attempt: OutboxAttempt): OutboxResult
}

class OutboxAttempt(
    val message: ClaimedOutboxMessage,
    val deadline: Instant,
    private val claimCheck: suspend () -> Boolean,
) {
    /** True while this attempt's claim is current and its lease covers [deadline]. */
    suspend fun isClaimHeld(): Boolean = claimCheck()
}

sealed interface OutboxResult {
    data object Sent : OutboxResult

    /** [reason] is a stable, low-cardinality code without personal data. */
    data class Cancelled(
        val reason: String,
    ) : OutboxResult {
        init {
            require(reason.isNotBlank()) { "reason must not be blank" }
        }
    }

    /** The domain is not ready yet. This does not count as a technical failure. */
    data class Deferred(
        val until: Instant,
    ) : OutboxResult

    /** The claim was lost before the side effect started, so the row is left untouched. */
    data object ClaimLost : OutboxResult
}

fun interface OutboxRetryPolicy {
    fun nextRetryAt(
        previousFailures: Int,
        failedAt: Instant,
    ): Instant
}

class ExponentialOutboxRetryPolicy(
    private val initialDelay: Duration = Duration.ofMinutes(1),
    private val maximumDelay: Duration = Duration.ofHours(1),
    private val jitterRatio: Double = 0.2,
    private val randomDouble: () -> Double = { Random.nextDouble() },
) : OutboxRetryPolicy {
    init {
        require(initialDelay >= Duration.ofSeconds(1)) { "initialDelay must be at least 1 second" }
        require(maximumDelay >= initialDelay) { "maximumDelay must be at least initialDelay" }
        require(jitterRatio in 0.0..<1.0) { "jitterRatio must be in [0.0, 1.0)" }
    }

    override fun nextRetryAt(
        previousFailures: Int,
        failedAt: Instant,
    ): Instant {
        val multiplier = 1L shl previousFailures.coerceIn(0, MAX_EXPONENT)
        val delayMillis =
            (initialDelay.toMillis() * multiplier).coerceAtMost(maximumDelay.toMillis())
        val jitter = 1.0 - jitterRatio * randomDouble().coerceIn(0.0, 1.0)
        return failedAt.plusMillis((delayMillis * jitter).toLong())
    }

    private companion object {
        const val MAX_EXPONENT = 30
    }
}
