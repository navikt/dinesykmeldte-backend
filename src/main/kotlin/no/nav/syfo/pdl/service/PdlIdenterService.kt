package no.nav.syfo.pdl.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import no.nav.syfo.application.metrics.IDENTER_FALLBACK_COUNTER
import no.nav.syfo.application.metrics.IDENTER_LOOKUP_COUNTER
import no.nav.syfo.azuread.AccessTokenClient
import no.nav.syfo.azuread.AccessTokenRequestFailedException
import no.nav.syfo.common.exception.ServiceUnavailableException
import no.nav.syfo.pdl.client.IDENTER_BATCH_SIZE
import no.nav.syfo.pdl.client.IDENTER_LOOKUP_TIMEOUT_MILLIS
import no.nav.syfo.pdl.client.PdlClient
import no.nav.syfo.pdl.client.isLookupTimeout
import no.nav.syfo.pdl.client.model.IdenterFailureReason
import no.nav.syfo.pdl.client.model.IdenterResult
import no.nav.syfo.util.logger
import kotlin.time.TimeSource

private const val ACCESS_TOKEN_TIMEOUT_MILLIS = 2_000L
private const val FIRST_RETRY_DELAY_MILLIS = 250L
private const val SECOND_RETRY_DELAY_MILLIS = 500L

class PdlIdenterService(
    private val pdlClient: PdlClient,
    private val accessTokenClient: AccessTokenClient,
    private val pdlScope: String,
) {
    suspend fun hentIdenter(identer: Collection<String>): Map<String, Set<String>> {
        val requested = identer.toSet()
        if (requested.isEmpty()) return emptyMap()
        val fresh = lookup(requested)
        val fallbackCounts = mutableMapOf<IdenterFailureReason, Int>()
        val resolved =
            requested.associateWith { ident ->
                when (val result = fresh[ident]) {
                    is IdenterResult.Complete -> {
                        IDENTER_LOOKUP_COUNTER.labels(result.outcome).inc()
                        result.identer
                    }
                    else -> {
                        val reason =
                            (result as? IdenterResult.Failure)?.reason
                                ?: IdenterFailureReason.INCOMPLETE
                        IDENTER_LOOKUP_COUNTER.labels("fallback").inc()
                        IDENTER_FALLBACK_COUNTER.labels(reason.metricValue).inc()
                        fallbackCounts[reason] = (fallbackCounts[reason] ?: 0) + 1
                        setOf(ident)
                    }
                }
            }
        if (fallbackCounts.isNotEmpty()) {
            logger().warn(
                "PDL identer lookup incomplete; using exact match for {} identer ({})",
                fallbackCounts.values.sum(),
                fallbackCounts.entries.joinToString { (reason, count) ->
                    "${reason.metricValue}=$count"
                },
            )
        }
        return resolved
    }

    suspend fun lookupForDeletion(batch: Set<String>): Map<String, IdenterResult> {
        require(batch.size <= IDENTER_BATCH_SIZE)
        val results = lookup(batch, forDeletion = true).toMutableMap()
        for (backoff in listOf(FIRST_RETRY_DELAY_MILLIS, SECOND_RETRY_DELAY_MILLIS)) {
            val pending = results.filterValues { it is IdenterResult.Failure && it.retryable }.keys
            if (pending.isEmpty()) break
            delay(backoff)
            results.putAll(lookup(pending, forDeletion = true))
        }
        return results
    }

    private suspend fun lookup(
        identer: Set<String>,
        forDeletion: Boolean = false,
    ): Map<String, IdenterResult> {
        if (identer.isEmpty()) return emptyMap()
        val started = TimeSource.Monotonic.markNow()
        val token =
            try {
                withTimeoutOrNull(ACCESS_TOKEN_TIMEOUT_MILLIS) {
                    accessTokenClient.getAccessToken(pdlScope)
                }
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                val retryable =
                    when (exception) {
                        is AccessTokenRequestFailedException -> exception.retryable
                        is ServiceUnavailableException, is java.net.ConnectException -> true
                        else -> exception.isLookupTimeout()
                    }
                return identer.associateWith {
                    IdenterResult.Failure(IdenterFailureReason.ACCESS_TOKEN_FAILED, retryable)
                }
            } ?: return identer.associateWith {
                IdenterResult.Failure(IdenterFailureReason.ACCESS_TOKEN_FAILED, retryable = true)
            }
        return try {
            pdlClient.hentIdenter(
                identer,
                token,
                timeoutMillis =
                    IDENTER_LOOKUP_TIMEOUT_MILLIS - started.elapsedNow().inWholeMilliseconds,
                forDeletion = forDeletion,
            )
        } catch (exception: CancellationException) {
            throw exception
        } catch (_: Exception) {
            identer.associateWith { IdenterResult.Failure(IdenterFailureReason.INCOMPLETE) }
        }
    }
}
