package no.nav.syfo.narmesteledervarsel.infrastructure

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import no.nav.syfo.application.outbox.MutableClock
import no.nav.syfo.application.outbox.OutboxAttempt
import no.nav.syfo.application.outbox.OutboxResult
import no.nav.syfo.application.outbox.domain.ClaimedOutboxMessage
import no.nav.syfo.narmesteledervarsel.application.NarmestelederVarselSettings
import no.nav.syfo.narmesteledervarsel.application.PublishSykmeldingVarselUseCase
import no.nav.syfo.narmesteledervarsel.application.SendtSykmelding
import no.nav.syfo.narmesteledervarsel.application.SykmeldingVarsel
import java.time.Duration
import java.time.Instant
import java.util.UUID

class SykmeldingVarselOutboxHandlerTest :
    FunSpec({
        val now = Instant.parse("2026-12-15T12:00:00Z")
        val maxAge = Duration.ofHours(72)
        val published = mutableListOf<SykmeldingVarsel>()
        val handler =
            SykmeldingVarselOutboxHandler(
                PublishSykmeldingVarselUseCase(
                    sykmeldinger = { SendtSykmelding("fnr-1", "org-1") },
                    narmesteledere = { _, _ -> true },
                    publisher = { varsel, _ -> published += varsel },
                    settings = NarmestelederVarselSettings(storageEnabled = true, maxAge = maxAge),
                    clock = MutableClock(now),
                ),
            )

        fun attempt(eventTimestamp: Instant): OutboxAttempt {
            val message =
                ClaimedOutboxMessage(
                    uuid = UUID.fromString("3f1d0a52-6a5e-4c55-9b44-2c1f6f0f2a10"),
                    messageType = NarmestelederVarselMessageType.SYKMELDING_VARSEL,
                    dedupKey = "sm-1",
                    externalRef = "sm-1",
                    payload = SykmeldingVarselPayload(eventTimestamp).toJson(),
                    failureCount = 0,
                    claimToken = UUID.randomUUID(),
                    leaseUntil = now.plusSeconds(120),
                )
            return OutboxAttempt(message, now.plusSeconds(10)) { true }
        }

        beforeEach { published.clear() }

        test("publiserer med radens uuid som EventId og sykmeldingId fra external_ref") {
            handler.handle(attempt(now.minusSeconds(60))) shouldBe OutboxResult.Sent

            published shouldBe
                listOf(
                    SykmeldingVarsel(
                        UUID.fromString("3f1d0a52-6a5e-4c55-9b44-2c1f6f0f2a10"),
                        "sm-1",
                        "fnr-1",
                        "org-1",
                    ),
                )
        }

        test("aldersgrensen regnes fra hendelsestiden i payload") {
            handler.handle(attempt(now.minus(maxAge).minusSeconds(1))) shouldBe
                OutboxResult.Cancelled("EXPIRED")
            published shouldBe emptyList()
        }
    })
