package no.nav.syfo.narmesteledervarsel.application

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.delay
import no.nav.syfo.application.outbox.MutableClock
import no.nav.syfo.narmesteledervarsel.domain.CancellationReason
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

private val claimedAt = Instant.parse("2026-12-15T12:00:00Z")
private val eventId = UUID.fromString("3f1d0a52-6a5e-4c55-9b44-2c1f6f0f2a10")
private const val SYKMELDING_ID = "sykmelding-1"
private const val FNR = "01017012345"
private const val ORGNUMMER = "999888777"
private val maxAge = Duration.ofHours(72)

class PublishSykmeldingVarselUseCaseTest :
    FunSpec({
        lateinit var clock: MutableClock
        lateinit var sykmeldinger: MutableMap<String, SendtSykmelding>
        lateinit var leaders: MutableSet<Pair<String, String>>
        lateinit var published: MutableList<Pair<SykmeldingVarsel, Duration>>
        var publish: suspend (SykmeldingVarsel, Duration) -> Unit = { _, _ -> }
        var onLookup: () -> Unit = {}
        var claimHeld = true

        fun useCase() =
            PublishSykmeldingVarselUseCase(
                sykmeldinger = {
                    onLookup()
                    sykmeldinger[it]
                },
                narmesteledere = { fnr, orgnummer -> (fnr to orgnummer) in leaders },
                publisher = { varsel, timeout ->
                    published += varsel to timeout
                    publish(varsel, timeout)
                },
                settings = NarmestelederVarselSettings(storageEnabled = true, maxAge = maxAge),
                clock = clock,
            )

        fun command(
            eventTimestamp: Instant = claimedAt.minus(Duration.ofHours(1)),
            deadline: Instant = claimedAt.plusSeconds(10),
        ) = PublishSykmeldingVarselCommand(eventId, SYKMELDING_ID, eventTimestamp, deadline)

        suspend fun execute(command: PublishSykmeldingVarselCommand = command()) =
            useCase().execute(command) { claimHeld }

        beforeEach {
            clock = MutableClock(claimedAt)
            sykmeldinger = mutableMapOf(SYKMELDING_ID to SendtSykmelding(FNR, ORGNUMMER))
            leaders = mutableSetOf(FNR to ORGNUMMER)
            published = mutableListOf()
            publish = { _, _ -> }
            onLookup = {}
            claimHeld = true
        }

        test("publiserer med radens uuid som EventId og gjenværende budsjett som tidsgrense") {
            execute() shouldBe PublishSykmeldingVarselResult.Published

            published shouldBe
                listOf(
                    SykmeldingVarsel(eventId, SYKMELDING_ID, FNR, ORGNUMMER) to
                        Duration.ofSeconds(10),
                )
        }

        test("et varsel som har passert aldersgrensen ved claim blir kansellert som EXPIRED") {
            val result = execute(command(eventTimestamp = claimedAt.minus(maxAge).minusSeconds(1)))

            result shouldBe PublishSykmeldingVarselResult.Cancelled(CancellationReason.EXPIRED)
            published shouldBe emptyList()
        }

        test("et varsel som passerer aldersgrensen før publisering blir kansellert som EXPIRED") {
            onLookup = { clock.now = clock.now.plusSeconds(2) }

            val result = execute(command(eventTimestamp = claimedAt.minus(maxAge).plusSeconds(1)))

            result shouldBe PublishSykmeldingVarselResult.Cancelled(CancellationReason.EXPIRED)
            published shouldBe emptyList()
        }

        test("en slettet sykmelding blir kansellert som SYKMELDING_DELETED") {
            sykmeldinger.clear()

            execute() shouldBe
                PublishSykmeldingVarselResult.Cancelled(CancellationReason.SYKMELDING_DELETED)
            published shouldBe emptyList()
        }

        test("uten aktiv nærmeste leder blir varselet kansellert som NO_ACTIVE_NARMESTELEDER") {
            leaders.clear()

            execute() shouldBe
                PublishSykmeldingVarselResult.Cancelled(CancellationReason.NO_ACTIVE_NARMESTELEDER)
            published shouldBe emptyList()
        }

        test("et korrigert svar om feil leder har tatt claimet, så porten kalles ikke") {
            claimHeld = false

            execute() shouldBe PublishSykmeldingVarselResult.ClaimLost
            published shouldBe emptyList()
        }

        test("porten kalles ikke når budsjettet er brukt opp etter oppslagene") {
            onLookup = { clock.now = clock.now.plusSeconds(10) }

            shouldThrow<SykmeldingVarselBudgetSpentException> { execute() }
            published shouldBe emptyList()
        }

        test("teknisk feil i porten kastes videre slik at workeren planlegger nytt forsøk") {
            publish = { _, _ -> error("nede") }

            shouldThrow<IllegalStateException> { execute() }
        }

        test("et portkall som overskrider budsjettet blir en teknisk feil, ikke en kansellering") {
            publish = { _, _ -> delay(10.seconds) }

            shouldThrow<SykmeldingVarselPublishTimeoutException> {
                execute(command(deadline = claimedAt.plusMillis(50)))
            }
        }
    })
