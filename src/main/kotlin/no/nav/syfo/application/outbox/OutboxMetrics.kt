package no.nav.syfo.application.outbox

import io.prometheus.client.Counter
import io.prometheus.client.Gauge
import no.nav.syfo.application.metrics.METRICS_NS
import no.nav.syfo.application.outbox.domain.OutboxMessageType
import java.time.Duration
import java.time.Instant

enum class OutboxAttemptOutcome {
    SENT,
    CANCELLED,
    DEFERRED,
    CLAIM_LOST,
    TECHNICAL_FAILURE,
    NOT_STARTED_BUDGET_SPENT,
}

object OutboxMetrics {
    private val attempts: Counter =
        Counter
            .build()
            .namespace(METRICS_NS)
            .name("outbox_attempts_total")
            .labelNames("message_type", "outcome")
            .help("Outbox attempts by outcome; technical failures are retried")
            .register()

    private val deleted: Counter =
        Counter
            .build()
            .namespace(METRICS_NS)
            .name("outbox_deleted_total")
            .labelNames("message_type")
            .help("Completed outbox rows deleted by retention")
            .register()

    private val dueReady: Gauge = gauge("outbox_due_ready", "Due READY outbox rows")
    private val oldestDueAge: Gauge =
        gauge("outbox_oldest_due_age_seconds", "Age of the oldest due READY outbox row")
    private val expiredClaims: Gauge =
        gauge("outbox_expired_claims", "CLAIMED outbox rows whose lease has expired")
    private val retrying: Gauge =
        gauge("outbox_retrying", "Pending outbox rows with at least one technical failure")

    fun recordAttempt(
        messageType: OutboxMessageType,
        outcome: OutboxAttemptOutcome,
    ) {
        attempts.labels(messageType.value, outcome.name).inc()
    }

    fun recordDeleted(
        messageType: OutboxMessageType,
        count: Int,
    ) {
        deleted.labels(messageType.value).inc(count.toDouble())
    }

    fun observe(
        messageType: OutboxMessageType,
        snapshot: OutboxQueueSnapshot,
        now: Instant,
    ) {
        val type = messageType.value
        dueReady.labels(type).set(snapshot.dueReadyCount.toDouble())
        oldestDueAge
            .labels(type)
            .set(
                snapshot.oldestDueAt
                    ?.let { Duration.between(it, now).seconds.coerceAtLeast(0) }
                    ?.toDouble() ?: 0.0,
            )
        expiredClaims.labels(type).set(snapshot.expiredClaimCount.toDouble())
        retrying.labels(type).set(snapshot.retryingCount.toDouble())
    }

    private fun gauge(
        name: String,
        help: String,
    ): Gauge =
        Gauge
            .build()
            .namespace(METRICS_NS)
            .name(name)
            .labelNames("message_type")
            .help(help)
            .register()
}
