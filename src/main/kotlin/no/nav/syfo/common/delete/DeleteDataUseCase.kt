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
        val initialDeletions = database.deleteOldData(LocalDate.now().minusMonths(4), cutoff)
        val candidates = database.hendelserWithoutExactMatch(cutoff)
        HENDELSE_CLEANUP_CANDIDATES.inc(candidates.values.sumOf { it.size.toDouble() })

        var countedUnresolvedRun = false
        var deletedHendelser = initialDeletions.deletedHendelser
        for (batch in candidates.keys.chunked(IDENTER_BATCH_SIZE)) {
            val lookups = pdl.lookupForDeletion(batch.toSet())
            val confirmedIdenter = mutableMapOf<String, Set<String>>()
            for (ident in batch) {
                val lookup = lookups[ident]
                if (lookup is IdenterResult.Complete && lookup.outcome == "found") {
                    confirmedIdenter[ident] = lookup.identer
                    continue
                }

                val reason =
                    when (lookup) {
                        is IdenterResult.Complete -> "not_found"
                        is IdenterResult.Failure -> lookup.reason.metricValue
                        null -> IdenterFailureReason.INCOMPLETE.metricValue
                    }
                val deferredCount = candidates.getValue(ident).size
                HENDELSE_CLEANUP_DEFERRED.labels(reason).inc(deferredCount.toDouble())
                if (!countedUnresolvedRun) {
                    HENDELSE_CLEANUP_UNRESOLVED_RUNS.inc()
                    countedUnresolvedRun = true
                }
            }
            if (confirmedIdenter.isNotEmpty()) {
                deletedHendelser += database.deleteUnmatchedHendelser(candidates, confirmedIdenter)
            }
        }
        return initialDeletions.copy(deletedHendelser = deletedHendelser)
    }
}
