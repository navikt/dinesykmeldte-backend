package no.nav.syfo.application.outbox

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import net.logstash.logback.argument.StructuredArguments.kv
import no.nav.syfo.application.outbox.domain.ClaimedOutboxMessage
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant

data class OutboxWorkerConfig(
    val batchSize: Int = 25,
    val leaseDuration: Duration = Duration.ofMinutes(2),
    val leaseBudgetFraction: Double = 0.8,
) {
    init {
        require(batchSize > 0) { "batchSize must be greater than zero" }
        require(
            !leaseDuration.isNegative && !leaseDuration.isZero,
        ) { "leaseDuration must be positive" }
        require(leaseBudgetFraction > 0.0 && leaseBudgetFraction < 1.0) {
            "leaseBudgetFraction must be in (0.0, 1.0)"
        }
    }

    /** Time from claim within which every attempt must finish, leaving a margin in the lease. */
    val budget: Duration
        get() = Duration.ofMillis((leaseDuration.toMillis() * leaseBudgetFraction).toLong())
}

/**
 * Claims rows in short transactions and handles them without holding a database connection. Rows
 * are coordinated across pods by PostgreSQL; a lease recovers rows after crashes and timeouts.
 */
class OutboxWorker(
    private val repository: OutboxRepository,
    handlers: List<OutboxMessageHandler>,
    private val clock: Clock = Clock.systemUTC(),
    private val config: OutboxWorkerConfig = OutboxWorkerConfig(),
) {
    private val log = LoggerFactory.getLogger(OutboxWorker::class.java)
    private val handlers = handlers.associateBy { it.messageType.value }.values.toList()

    init {
        require(handlers.isNotEmpty()) { "At least one outbox handler must be registered" }
        require(handlers.size == this.handlers.size) { "Only one handler per message type" }
        this.handlers.forEach {
            require(!it.attemptTimeout.isNegative && !it.attemptTimeout.isZero) {
                "attemptTimeout must be positive"
            }
            require(it.attemptTimeout <= config.budget) {
                "attemptTimeout must fit within the lease budget"
            }
        }
    }

    suspend fun runOnce() {
        handlers.forEach { handler ->
            processBatch(handler)
            val observedAt = clock.instant()
            OutboxMetrics.observe(
                handler.messageType,
                repository.queueSnapshot(handler.messageType, observedAt),
                observedAt,
            )
        }
    }

    private suspend fun processBatch(handler: OutboxMessageHandler) {
        val batchStartedAt = clock.instant()
        val budgetEndsAt = batchStartedAt.plus(config.budget)
        val capacity = (config.budget.toMillis() / handler.attemptTimeout.toMillis()).toInt()
        val claimed =
            repository.claim(
                messageType = handler.messageType,
                now = batchStartedAt,
                limit = minOf(config.batchSize, capacity),
                leaseDuration = config.leaseDuration,
            )

        for ((index, message) in claimed.withIndex()) {
            currentCoroutineContext().ensureActive()
            val deadline = clock.instant().plus(handler.attemptTimeout)
            if (deadline > budgetEndsAt) {
                // The remaining rows keep their lease and are reclaimed when it expires.
                OutboxMetrics.recordAttempt(
                    handler.messageType,
                    OutboxAttemptOutcome.NOT_STARTED_BUDGET_SPENT,
                )
                log.warn(
                    "Stopping outbox batch because the lease budget is spent {} {}",
                    kv("message_type", handler.messageType.value),
                    kv("unprocessed_count", claimed.size - index),
                )
                break
            }
            val outcome = process(handler, message, deadline)
            OutboxMetrics.recordAttempt(handler.messageType, outcome)
        }
    }

    private suspend fun process(
        handler: OutboxMessageHandler,
        message: ClaimedOutboxMessage,
        deadline: Instant,
    ): OutboxAttemptOutcome {
        val attempt =
            OutboxAttempt(message, deadline) {
                repository.isClaimHeld(message.uuid, message.claimToken, deadline)
            }
        val result =
            try {
                handler.handle(attempt).also { it.requireValid(clock.instant()) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return recordFailure(handler, message, e)
            }

        val token = message.claimToken
        val (transitioned, outcome) =
            when (result) {
                OutboxResult.Sent -> {
                    repository.markSent(message.uuid, token, clock.instant()) to
                        OutboxAttemptOutcome.SENT
                }

                is OutboxResult.Cancelled -> {
                    repository.markCancelled(message.uuid, token, result.reason, clock.instant()) to
                        OutboxAttemptOutcome.CANCELLED
                }

                is OutboxResult.Deferred -> {
                    repository.defer(message.uuid, token, result.until) to
                        OutboxAttemptOutcome.DEFERRED
                }

                OutboxResult.ClaimLost -> {
                    false to OutboxAttemptOutcome.CLAIM_LOST
                }
            }
        if (!transitioned) {
            logClaimLost(message)
            return OutboxAttemptOutcome.CLAIM_LOST
        }
        return outcome
    }

    private suspend fun recordFailure(
        handler: OutboxMessageHandler,
        message: ClaimedOutboxMessage,
        cause: Exception,
    ): OutboxAttemptOutcome {
        val failedAt = clock.instant()
        val retryAt = handler.retryPolicy.nextRetryAt(message.failureCount, failedAt)
        val recorded = repository.recordFailure(message.uuid, message.claimToken, failedAt, retryAt)
        if (!recorded) {
            logClaimLost(message)
            return OutboxAttemptOutcome.CLAIM_LOST
        }
        // Only the exception type is logged; messages from external systems may contain data.
        log.warn(
            "Outbox attempt failed; retry scheduled {} {} {}",
            kv("outbox_uuid", message.uuid),
            kv("message_type", message.messageType.value),
            kv("exception_type", cause::class.java.simpleName),
        )
        return OutboxAttemptOutcome.TECHNICAL_FAILURE
    }

    private fun logClaimLost(message: ClaimedOutboxMessage) {
        log.warn(
            "Ignored outbox result because the claim was lost {} {}",
            kv("outbox_uuid", message.uuid),
            kv("message_type", message.messageType.value),
        )
    }

    private fun OutboxResult.requireValid(now: Instant) {
        if (this is OutboxResult.Deferred) {
            require(until > now) { "Deferred outbox messages must be scheduled in the future" }
        }
    }
}
