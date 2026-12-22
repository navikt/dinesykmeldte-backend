package no.nav.syfo.application.outbox

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import net.logstash.logback.argument.StructuredArguments.kv
import org.slf4j.LoggerFactory
import kotlin.time.Duration

private val log = LoggerFactory.getLogger("no.nav.syfo.application.outbox.OutboxTaskLoop")

/** Runs [action] every [interval] until cancelled. A failed run is logged and the loop continues. */
suspend fun runOutboxTaskPeriodically(
    taskName: String,
    interval: Duration,
    action: suspend () -> Unit,
) {
    while (currentCoroutineContext().isActive) {
        try {
            action()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Only the exception type is logged; messages may contain data from external systems.
            log.error(
                "Outbox task failed {} {}",
                kv("task", taskName),
                kv("exception_type", e::class.java.simpleName),
            )
        }
        delay(interval)
    }
}
