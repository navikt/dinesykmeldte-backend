package no.nav.syfo.narmesteledervarsel.infrastructure

import io.prometheus.client.Counter
import no.nav.syfo.application.metrics.METRICS_NS
import no.nav.syfo.narmesteledervarsel.application.ScheduleSykmeldingVarselMetrics
import no.nav.syfo.narmesteledervarsel.application.ScheduleSykmeldingVarselResult
import no.nav.syfo.narmesteledervarsel.domain.SykmeldingVarselDecision

/** Why a sent sykmelding never reached the varsel decision. */
enum class SykmeldingVarselNotEvaluatedReason {
    SYKMELDING_OUTDATED,
    NAME_NOT_FOUND_IN_PDL,
    SYKETILFELLE_NOT_FOUND,
}

object NarmestelederVarselMetrics : ScheduleSykmeldingVarselMetrics {
    private val decisionCounter: Counter =
        Counter
            .build()
            .namespace(METRICS_NS)
            .name("narmesteleder_varsel_decision_total")
            .labelNames("outcome", "reason", "classification", "effect")
            .help("Varsel decisions for sykmeldinger sent to the employer")
            .register()

    private val notEvaluatedCounter: Counter =
        Counter
            .build()
            .namespace(METRICS_NS)
            .name("narmesteleder_varsel_not_evaluated_total")
            .labelNames("reason")
            .help("Sent sykmeldinger skipped before the varsel decision")
            .register()

    override fun recordDecision(result: ScheduleSykmeldingVarselResult) {
        val (outcome, reason) =
            when (val decision = result.decision) {
                SykmeldingVarselDecision.Schedule -> "schedule" to "none"
                is SykmeldingVarselDecision.Skip -> "skip" to decision.reason.name
                is SykmeldingVarselDecision.Cancel -> "cancel" to decision.reason.name
            }
        decisionCounter
            .labels(outcome, reason, result.classification.name, result.effect.name)
            .inc()
    }

    fun recordNotEvaluated(reason: SykmeldingVarselNotEvaluatedReason) {
        notEvaluatedCounter.labels(reason.name).inc()
    }
}
