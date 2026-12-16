package no.nav.syfo.narmesteledervarsel

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import no.nav.syfo.application.outbox.FakeOutboxRepository
import no.nav.syfo.narmesteledervarsel.application.NarmestelederVarselSettings
import no.nav.syfo.narmesteledervarsel.application.SykmeldingVarselPublisher
import java.time.Clock
import java.time.Duration

class NarmestelederVarselTasksTest :
    FunSpec({
        val maxAge = Duration.ofHours(72)
        val publisher = SykmeldingVarselPublisher { _, _ -> }

        fun taskNames(
            storageEnabled: Boolean,
            publishingEnabled: Boolean,
            publisher: SykmeldingVarselPublisher?,
        ) = narmestelederVarselTasks(
            settings = NarmestelederVarselSettings(storageEnabled, maxAge, publishingEnabled),
            outbox = FakeOutboxRepository(),
            sykmeldinger = { null },
            narmesteledere = { _, _ -> false },
            publisher = publisher,
            clock = Clock.systemUTC(),
        ).tasks.map { it.name }

        test("med publisering av starter ikke workeren, men sletting kjører når lagring er på") {
            taskNames(storageEnabled = true, publishingEnabled = false, publisher) shouldBe
                listOf("narmesteleder-varsel-retention")
            taskNames(storageEnabled = false, publishingEnabled = false, publisher = null) shouldBe
                emptyList()
        }

        test("med publisering på starter både worker og sletting") {
            taskNames(storageEnabled = true, publishingEnabled = true, publisher) shouldBe
                listOf("narmesteleder-varsel-publish", "narmesteleder-varsel-retention")
        }

        test("appen stopper ved oppstart når publisering er på uten adapter") {
            shouldThrow<IllegalArgumentException> {
                taskNames(storageEnabled = true, publishingEnabled = true, publisher = null)
            }
        }

        test("appen stopper ved oppstart når publisering er på og lagring er av") {
            shouldThrow<IllegalArgumentException> {
                NarmestelederVarselSettings(
                    storageEnabled = false,
                    maxAge = maxAge,
                    publishingEnabled = true,
                )
            }
        }
    })
