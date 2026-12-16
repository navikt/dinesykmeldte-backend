package no.nav.syfo.common.delete

import no.nav.syfo.application.metrics.HENDELSE_CLEANUP_CANDIDATES
import no.nav.syfo.application.metrics.HENDELSE_CLEANUP_DEFERRED
import no.nav.syfo.application.metrics.HENDELSE_CLEANUP_UNRESOLVED_RUNS
import no.nav.syfo.pdl.client.IDENTER_BATCH_SIZE
import no.nav.syfo.pdl.client.model.IdenterFailureReason
import no.nav.syfo.pdl.client.model.IdenterResult
import no.nav.syfo.pdl.service.PdlIdenterService
import java.time.Instant
import java.time.LocalDate

class DeleteDataUseCase(
    private val database: DeleteDataDb,
    private val pdl: PdlIdenterService,
) {
    suspend fun execute(): DeleteResult {
        val cutoff = Instant.now()
        val result = database.deleteOldData(LocalDate.now().minusMonths(4), cutoff)
        val candidates = database.hendelserWithoutExactMatch(cutoff)
        HENDELSE_CLEANUP_CANDIDATES.inc(candidates.values.sumOf { it.size.toDouble() })
        var unresolved = false
        var deleted = result.deletedHendelser
        for (batch in candidates.keys.chunked(IDENTER_BATCH_SIZE)) {
            val results = pdl.lookupForDeletion(batch.toSet())
            val confirmed = mutableMapOf<String, Set<String>>()
            for (ident in batch) {
                val lookup = results[ident]
                if (lookup is IdenterResult.Complete && lookup.outcome == "found") {
                    confirmed[ident] = lookup.identer
                } else {
                    val reason =
                        when (lookup) {
                            is IdenterResult.Complete -> "not_found"
                            is IdenterResult.Failure -> lookup.reason.metricValue
                            null -> IdenterFailureReason.INCOMPLETE.metricValue
                        }
                    val count = candidates.getValue(ident).size
                    HENDELSE_CLEANUP_DEFERRED.labels(reason).inc(count.toDouble())
                    if (!unresolved) {
                        HENDELSE_CLEANUP_UNRESOLVED_RUNS.inc()
                        unresolved = true
                    }
                }
            }
            if (confirmed.isNotEmpty()) {
                deleted += database.deleteUnmatchedHendelser(candidates, confirmed)
            }
        }
        return result.copy(deletedHendelser = deleted)
    }
}
