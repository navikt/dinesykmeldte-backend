package no.nav.syfo.narmesteledervarsel.application

import kotlinx.coroutines.withTimeoutOrNull
import no.nav.syfo.narmesteledervarsel.domain.CancellationReason
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.time.toKotlinDuration

/** [eventId] is the outbox row's uuid and stays the same for every attempt. */
data class PublishSykmeldingVarselCommand(
    val eventId: UUID,
    val sykmeldingId: String,
    val eventTimestamp: Instant,
    val deadline: Instant,
)

sealed interface PublishSykmeldingVarselResult {
    data object Published : PublishSykmeldingVarselResult

    data class Cancelled(
        val reason: CancellationReason,
    ) : PublishSykmeldingVarselResult

    data object ClaimLost : PublishSykmeldingVarselResult
}

data class SendtSykmelding(
    val fnr: String,
    val orgnummer: String,
) {
    override fun toString(): String = "SendtSykmelding(***)"
}

data class SykmeldingVarsel(
    val eventId: UUID,
    val sykmeldingId: String,
    val fnr: String,
    val orgnummer: String,
) {
    override fun toString(): String = "SykmeldingVarsel(eventId=$eventId)"
}

fun interface SendtSykmeldingLookup {
    suspend fun find(sykmeldingId: String): SendtSykmelding?
}

fun interface SykmeldingVarselPublisher {
    /**
     * Returns when delivery is confirmed, not when the leader has received the varsel. Must use
     * [SykmeldingVarsel.eventId] as the idempotency key and give up within [timeout].
     */
    suspend fun publish(
        varsel: SykmeldingVarsel,
        timeout: Duration,
    )
}

class SykmeldingVarselBudgetSpentException : RuntimeException("No time left to publish varsel")

class SykmeldingVarselPublishTimeoutException :
    RuntimeException("Publishing varsel exceeded the attempt budget")

/** Reads fresh state before publishing. Throws on technical failure so the attempt is retried. */
class PublishSykmeldingVarselUseCase(
    private val sykmeldinger: SendtSykmeldingLookup,
    private val narmesteledere: ActiveNarmestelederLookup,
    private val publisher: SykmeldingVarselPublisher,
    private val settings: NarmestelederVarselSettings,
    private val clock: Clock,
) {
    suspend fun execute(
        command: PublishSykmeldingVarselCommand,
        isClaimHeld: suspend () -> Boolean,
    ): PublishSykmeldingVarselResult {
        if (command.isExpired()) return cancelled(CancellationReason.EXPIRED)
        val sykmelding =
            sykmeldinger.find(command.sykmeldingId)
                ?: return cancelled(CancellationReason.SYKMELDING_DELETED)
        if (!narmesteledere.hasActiveNarmesteleder(sykmelding.fnr, sykmelding.orgnummer)) {
            return cancelled(CancellationReason.NO_ACTIVE_NARMESTELEDER)
        }
        if (command.isExpired()) return cancelled(CancellationReason.EXPIRED)

        val remaining = Duration.between(clock.instant(), command.deadline)
        if (remaining.isNegative || remaining.isZero) throw SykmeldingVarselBudgetSpentException()
        if (!isClaimHeld()) return PublishSykmeldingVarselResult.ClaimLost

        val varsel =
            SykmeldingVarsel(
                command.eventId,
                command.sykmeldingId,
                sykmelding.fnr,
                sykmelding.orgnummer,
            )
        // A timeout must not escape as CancellationException, which would stop the worker.
        withTimeoutOrNull(remaining.toKotlinDuration()) { publisher.publish(varsel, remaining) }
            ?: throw SykmeldingVarselPublishTimeoutException()
        return PublishSykmeldingVarselResult.Published
    }

    private fun PublishSykmeldingVarselCommand.isExpired() =
        eventTimestamp.plus(settings.maxAge).isBefore(clock.instant())

    private fun cancelled(reason: CancellationReason) =
        PublishSykmeldingVarselResult.Cancelled(reason)
}
