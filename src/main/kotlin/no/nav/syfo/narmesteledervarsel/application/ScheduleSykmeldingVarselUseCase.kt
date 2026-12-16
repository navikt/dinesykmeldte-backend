package no.nav.syfo.narmesteledervarsel.application

import no.nav.syfo.narmesteledervarsel.domain.CancellationReason
import no.nav.syfo.narmesteledervarsel.domain.SendtSykmeldingHendelse
import no.nav.syfo.narmesteledervarsel.domain.SykefravaerClassification
import no.nav.syfo.narmesteledervarsel.domain.SykmeldingVarselDecision
import no.nav.syfo.narmesteledervarsel.domain.classifySykefravaer
import no.nav.syfo.narmesteledervarsel.domain.decideWithActiveLeader
import no.nav.syfo.narmesteledervarsel.domain.decideWithoutLookups
import java.time.Clock
import java.time.Instant
import java.time.LocalDate

data class ScheduleSykmeldingVarselCommand(
    val hendelse: SendtSykmeldingHendelse,
    val fnr: String,
    val orgnummer: String?,
    val tidligsteFom: LocalDate?,
)

enum class SykmeldingVarselEffect {
    STORED,
    ALREADY_STORED,
    CANCELLED,
    NOTHING_TO_CANCEL,
    STORAGE_DISABLED,
    NONE,
}

data class ScheduleSykmeldingVarselResult(
    val decision: SykmeldingVarselDecision,
    val effect: SykmeldingVarselEffect,
    val classification: SykefravaerClassification,
)

data class NewSykmeldingVarsel(
    val sykmeldingId: String,
    val eventTimestamp: Instant,
    val availableAt: Instant,
)

interface SykmeldingVarselQueue {
    /** Returns false when a row for the sykmelding already exists. */
    suspend fun schedule(varsel: NewSykmeldingVarsel): Boolean

    /** Cancels a READY or CLAIMED row and never creates one. Returns false if nothing changed. */
    suspend fun cancelPending(
        sykmeldingId: String,
        reason: CancellationReason,
        now: Instant,
    ): Boolean
}

fun interface ActiveNarmestelederLookup {
    suspend fun hasActiveNarmesteleder(
        fnr: String,
        orgnummer: String,
    ): Boolean
}

fun interface SykefravaerStartLookup {
    suspend fun startdatoSykefravaer(fnr: String): LocalDate?
}

interface ScheduleSykmeldingVarselMetrics {
    fun recordDecision(result: ScheduleSykmeldingVarselResult)
}

class ScheduleSykmeldingVarselUseCase(
    private val queue: SykmeldingVarselQueue,
    private val narmesteledere: ActiveNarmestelederLookup,
    private val sykefravaerStart: SykefravaerStartLookup,
    private val metrics: ScheduleSykmeldingVarselMetrics,
    private val settings: NarmestelederVarselSettings,
    private val clock: Clock,
) {
    suspend fun execute(command: ScheduleSykmeldingVarselCommand): ScheduleSykmeldingVarselResult {
        val now = clock.instant()
        val hendelse = command.hendelse
        val decision =
            hendelse.decideWithoutLookups(now, settings.maxAge)
                ?: decideWithActiveLeader(hasActiveNarmesteleder = getActiveNarmesteleder(command))
        val classification =
            if (hendelse.erSvarOppdatering) {
                SykefravaerClassification.NOT_APPLICABLE
            } else {
                classifySykefravaer(
                    sykefravaerStart.startdatoSykefravaer(command.fnr),
                    command.tidligsteFom,
                )
            }

        val effect = apply(decision, hendelse, now)
        return ScheduleSykmeldingVarselResult(decision, effect, classification)
            .also(metrics::recordDecision)
    }

    private suspend fun getActiveNarmesteleder(command: ScheduleSykmeldingVarselCommand) =
        command.orgnummer != null &&
            narmesteledere.hasActiveNarmesteleder(
                command.fnr,
                command.orgnummer,
            )

    private suspend fun apply(
        decision: SykmeldingVarselDecision,
        hendelse: SendtSykmeldingHendelse,
        now: Instant,
    ): SykmeldingVarselEffect {
        if (!settings.storageEnabled) return SykmeldingVarselEffect.STORAGE_DISABLED
        val varsel = NewSykmeldingVarsel(hendelse.sykmeldingId, hendelse.eventTimestamp, now)

        return when (decision) {
            is SykmeldingVarselDecision.Skip -> {
                SykmeldingVarselEffect.NONE
            }

            is SykmeldingVarselDecision.Schedule -> {
                if (queue.schedule(varsel)) {
                    SykmeldingVarselEffect.STORED
                } else {
                    SykmeldingVarselEffect.ALREADY_STORED
                }
            }

            is SykmeldingVarselDecision.Cancel -> {
                if (queue.cancelPending(hendelse.sykmeldingId, decision.reason, now)) {
                    SykmeldingVarselEffect.CANCELLED
                } else {
                    SykmeldingVarselEffect.NOTHING_TO_CANCEL
                }
            }
        }
    }
}
