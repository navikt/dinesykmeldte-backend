package no.nav.syfo.narmesteledervarsel

import no.nav.syfo.application.outbox.OutboxRepository
import no.nav.syfo.application.outbox.OutboxRetention
import no.nav.syfo.application.outbox.OutboxWorker
import no.nav.syfo.narmesteledervarsel.application.ActiveNarmestelederLookup
import no.nav.syfo.narmesteledervarsel.application.NarmestelederVarselSettings
import no.nav.syfo.narmesteledervarsel.application.PublishSykmeldingVarselUseCase
import no.nav.syfo.narmesteledervarsel.application.SendtSykmeldingLookup
import no.nav.syfo.narmesteledervarsel.application.SykmeldingVarselPublisher
import no.nav.syfo.narmesteledervarsel.infrastructure.NarmestelederVarselMessageType
import no.nav.syfo.narmesteledervarsel.infrastructure.SykmeldingVarselOutboxHandler
import java.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

data class NarmestelederVarselTask(
    val name: String,
    val interval: Duration,
    val run: suspend () -> Unit,
)

class NarmestelederVarselTasks(
    val tasks: List<NarmestelederVarselTask>,
)

/** Fails at startup when publishing is enabled without a publisher adapter. */
fun narmestelederVarselTasks(
    settings: NarmestelederVarselSettings,
    outbox: OutboxRepository,
    sykmeldinger: SendtSykmeldingLookup,
    narmesteledere: ActiveNarmestelederLookup,
    publisher: SykmeldingVarselPublisher?,
    clock: Clock,
): NarmestelederVarselTasks {
    if (!settings.storageEnabled) return NarmestelederVarselTasks(emptyList())
    require(!settings.publishingEnabled || publisher != null) {
        "Narmesteleder varsel publishing is enabled, but no SykmeldingVarselPublisher is bound"
    }

    val retention =
        OutboxRetention(
            repository = outbox,
            messageTypes = listOf(NarmestelederVarselMessageType.SYKMELDING_VARSEL),
            clock = clock,
            retentionPeriod = NarmestelederVarselSettings.COMPLETED_ROW_RETENTION,
        )
    val publish =
        publisher?.takeIf { settings.publishingEnabled }?.let {
            val useCase =
                PublishSykmeldingVarselUseCase(sykmeldinger, narmesteledere, it, settings, clock)
            val worker = OutboxWorker(outbox, listOf(SykmeldingVarselOutboxHandler(useCase)), clock)
            NarmestelederVarselTask("narmesteleder-varsel-publish", 30.seconds, worker::runOnce)
        }
    return NarmestelederVarselTasks(
        listOfNotNull(
            publish,
            NarmestelederVarselTask("narmesteleder-varsel-retention", 1.hours) {
                retention.runOnce()
            },
        ),
    )
}
