package no.nav.syfo.narmesteledervarsel.domain

import java.time.Duration
import java.time.Instant
import java.time.LocalDate

enum class JaNei {
    JA,
    NEI,
}

data class SendtSykmeldingHendelse(
    val sykmeldingId: String,
    val statusEvent: String,
    val eventTimestamp: Instant,
    val erSvarOppdatering: Boolean,
    val riktigNarmesteLeder: JaNei?,
    val nyNarmesteLeder: JaNei?,
) {
    val lederErFeil: Boolean
        get() = riktigNarmesteLeder == JaNei.NEI || nyNarmesteLeder == JaNei.JA
}

enum class SkipReason {
    ANSWER_UPDATE,
    NOT_SENDT,
    WRONG_LEADER,
    TOO_OLD,
    NO_ACTIVE_NARMESTELEDER,
}

enum class CancellationReason {
    WRONG_LEADER,
    EXPIRED,
    SYKMELDING_DELETED,
    NO_ACTIVE_NARMESTELEDER,
}

sealed interface SykmeldingVarselDecision {
    data object Schedule : SykmeldingVarselDecision

    data class Skip(
        val reason: SkipReason,
    ) : SykmeldingVarselDecision

    data class Cancel(
        val reason: CancellationReason,
    ) : SykmeldingVarselDecision
}

/** Rules that need no lookups. Returns null when the event still needs an active-leader check. */
fun SendtSykmeldingHendelse.decideWithoutLookups(
    now: Instant,
    maxAge: Duration,
): SykmeldingVarselDecision? =
    when {
        erSvarOppdatering && lederErFeil -> {
            SykmeldingVarselDecision.Cancel(CancellationReason.WRONG_LEADER)
        }

        erSvarOppdatering -> {
            SykmeldingVarselDecision.Skip(SkipReason.ANSWER_UPDATE)
        }

        statusEvent != STATUS_SENDT -> {
            SykmeldingVarselDecision.Skip(SkipReason.NOT_SENDT)
        }

        lederErFeil -> {
            SykmeldingVarselDecision.Skip(SkipReason.WRONG_LEADER)
        }

        eventTimestamp.plus(maxAge).isBefore(now) -> {
            SykmeldingVarselDecision.Skip(SkipReason.TOO_OLD)
        }

        else -> {
            null
        }
    }

fun decideWithActiveLeader(hasActiveNarmesteleder: Boolean): SykmeldingVarselDecision {
    if (!hasActiveNarmesteleder) {
        return SykmeldingVarselDecision.Skip(SkipReason.NO_ACTIVE_NARMESTELEDER)
    }

    return SykmeldingVarselDecision.Schedule
}

/** An estimate for metrics only; it never changes the decision. */
enum class SykefravaerClassification {
    FIRST,
    EXTENSION,
    UNKNOWN,
    NOT_APPLICABLE,
}

fun classifySykefravaer(
    startdatoSykefravaer: LocalDate?,
    tidligsteFom: LocalDate?,
): SykefravaerClassification =
    when {
        startdatoSykefravaer == null || tidligsteFom == null -> SykefravaerClassification.UNKNOWN
        startdatoSykefravaer.isBefore(tidligsteFom) -> SykefravaerClassification.EXTENSION
        else -> SykefravaerClassification.FIRST
    }

private const val STATUS_SENDT = "SENDT"
