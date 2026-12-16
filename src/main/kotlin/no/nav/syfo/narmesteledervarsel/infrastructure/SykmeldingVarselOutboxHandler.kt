package no.nav.syfo.narmesteledervarsel.infrastructure

import no.nav.syfo.application.outbox.OutboxAttempt
import no.nav.syfo.application.outbox.OutboxMessageHandler
import no.nav.syfo.application.outbox.OutboxResult
import no.nav.syfo.application.outbox.domain.OutboxMessageType
import no.nav.syfo.narmesteledervarsel.application.PublishSykmeldingVarselCommand
import no.nav.syfo.narmesteledervarsel.application.PublishSykmeldingVarselResult
import no.nav.syfo.narmesteledervarsel.application.PublishSykmeldingVarselUseCase
import java.time.Duration

class SykmeldingVarselOutboxHandler(
    private val publishSykmeldingVarsel: PublishSykmeldingVarselUseCase,
) : OutboxMessageHandler {
    override val messageType: OutboxMessageType = NarmestelederVarselMessageType.SYKMELDING_VARSEL
    override val attemptTimeout: Duration = Duration.ofSeconds(10)

    override suspend fun handle(attempt: OutboxAttempt): OutboxResult {
        val message = attempt.message
        val command =
            PublishSykmeldingVarselCommand(
                eventId = message.uuid,
                sykmeldingId = message.externalRef,
                eventTimestamp = SykmeldingVarselPayload.fromJson(message.payload).eventTimestamp,
                deadline = attempt.deadline,
            )
        return when (val result = publishSykmeldingVarsel.execute(command, attempt::isClaimHeld)) {
            is PublishSykmeldingVarselResult.Published -> OutboxResult.Sent
            is PublishSykmeldingVarselResult.Cancelled -> OutboxResult.Cancelled(result.reason.name)
            is PublishSykmeldingVarselResult.ClaimLost -> OutboxResult.ClaimLost
        }
    }
}
