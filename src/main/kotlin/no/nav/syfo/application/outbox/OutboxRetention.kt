package no.nav.syfo.application.outbox

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import net.logstash.logback.argument.StructuredArguments.kv
import no.nav.syfo.application.outbox.domain.OutboxMessageType
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration

/** Deletes SENT and CANCELLED rows in small batches. Safe to run on every pod at the same time. */
class OutboxRetention(
    private val repository: OutboxRepository,
    private val messageTypes: List<OutboxMessageType>,
    private val clock: Clock = Clock.systemUTC(),
    private val retentionPeriod: Duration,
    private val batchSize: Int = 500,
) {
    private val log = LoggerFactory.getLogger(OutboxRetention::class.java)

    init {
        require(messageTypes.isNotEmpty()) { "At least one message type is required" }
        require(!retentionPeriod.isNegative && !retentionPeriod.isZero) {
            "retentionPeriod must be positive"
        }
        require(batchSize > 0) { "batchSize must be greater than zero" }
    }

    /** Returns the number of deleted rows. */
    suspend fun runOnce(): Int =
        messageTypes.sumOf { messageType ->
            val completedBefore = clock.instant().minus(retentionPeriod)
            var total = 0
            do {
                currentCoroutineContext().ensureActive()
                val deleted = repository.deleteCompleted(messageType, completedBefore, batchSize)
                total += deleted
            } while (deleted == batchSize)
            OutboxMetrics.recordDeleted(messageType, total)
            if (total > 0) {
                log.info(
                    "Deleted completed outbox rows {} {}",
                    kv("message_type", messageType.value),
                    kv("deleted_count", total),
                )
            }
            total
        }
}
