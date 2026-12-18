package no.nav.syfo.narmesteledervarsel.application

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import no.nav.syfo.narmesteledervarsel.domain.CancellationReason
import no.nav.syfo.narmesteledervarsel.domain.JaNei
import no.nav.syfo.narmesteledervarsel.domain.SendtSykmeldingHendelse
import no.nav.syfo.narmesteledervarsel.domain.SkipReason
import no.nav.syfo.narmesteledervarsel.domain.SykefravaerClassification
import no.nav.syfo.narmesteledervarsel.domain.SykmeldingVarselDecision
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

private val now = Instant.parse("2026-12-15T12:00:00Z")
private const val FNR = "01017012345"
private const val ORGNUMMER = "999888777"
private const val SYKMELDING_ID = "sykmelding-1"
private val fom = LocalDate.parse("2026-12-10")

class ScheduleSykmeldingVarselUseCaseTest :
    FunSpec({
        lateinit var queue: FakeSykmeldingVarselQueue
        lateinit var leaders: MutableSet<Pair<String, String>>
        lateinit var startdatoer: MutableMap<String, LocalDate>
        lateinit var metrics: RecordingMetrics

        fun useCase(storageEnabled: Boolean = true) =
            ScheduleSykmeldingVarselUseCase(
                queue = queue,
                narmesteledere = { fnr, orgnummer -> (fnr to orgnummer) in leaders },
                sykefravaerStart = { fnr -> startdatoer[fnr] },
                metrics = metrics,
                settings = NarmestelederVarselSettings(storageEnabled, Duration.ofHours(72)),
                clock = Clock.fixed(now, ZoneOffset.UTC),
            )

        beforeEach {
            queue = FakeSykmeldingVarselQueue()
            leaders = mutableSetOf(FNR to ORGNUMMER)
            startdatoer = mutableMapOf(FNR to fom)
            metrics = RecordingMetrics()
        }

        test("lagrer ett varsel med uendret hendelsestid for SENDT-hendelse med aktiv leder") {
            val eventTimestamp = now.minus(Duration.ofHours(72))

            val result = useCase().execute(command(eventTimestamp = eventTimestamp))

            result.decision shouldBe SykmeldingVarselDecision.Schedule
            result.effect shouldBe SykmeldingVarselEffect.STORED
            val row = queue.rows.values.single()
            row.varsel.eventTimestamp shouldBe eventTimestamp
            metrics.results shouldBe listOf(result)
        }

        test("replay av samme hendelse gir ikke en ekstra rad") {
            useCase().execute(command())

            val replay = useCase().execute(command())

            replay.effect shouldBe SykmeldingVarselEffect.ALREADY_STORED
            queue.rows.size shouldBe 1
        }

        context("lagrer ingen rad") {
            data class Case(
                val name: String,
                val command: ScheduleSykmeldingVarselCommand,
                val reason: SkipReason,
                val leaderExists: Boolean = true,
            )
            listOf(
                Case(
                    "når den ansatte har svart at nærmeste leder er feil",
                    command(riktigNarmesteLeder = JaNei.NEI),
                    SkipReason.WRONG_LEADER,
                ),
                Case(
                    "når den ansatte har bedt om ny nærmeste leder",
                    command(nyNarmesteLeder = JaNei.JA),
                    SkipReason.WRONG_LEADER,
                ),
                Case(
                    "når hendelsen er eldre enn aldersgrensen",
                    command(eventTimestamp = now.minus(Duration.ofHours(72)).minusSeconds(1)),
                    SkipReason.TOO_OLD,
                ),
                Case(
                    "når den ansatte ikke har aktiv leder for samme orgnummer",
                    command(),
                    SkipReason.NO_ACTIVE_NARMESTELEDER,
                    leaderExists = false,
                ),
                Case(
                    "for en svarkorrigering, selv med aktiv leder",
                    command(erSvarOppdatering = true),
                    SkipReason.ANSWER_UPDATE,
                ),
                Case(
                    "når hendelsen ikke er SENDT",
                    command(statusEvent = "APEN"),
                    SkipReason.NOT_SENDT,
                ),
            ).forEach { case ->
                test(case.name) {
                    if (!case.leaderExists) leaders.clear()

                    val result = useCase().execute(case.command)

                    result.decision shouldBe SykmeldingVarselDecision.Skip(case.reason)
                    result.effect shouldBe SykmeldingVarselEffect.NONE
                    queue.rows.size shouldBe 0
                }
            }
        }

        test("en svarkorrigering om feil leder kansellerer et ventende varsel") {
            useCase().execute(command())

            val result =
                useCase().execute(
                    command(erSvarOppdatering = true, riktigNarmesteLeder = JaNei.NEI),
                )

            result.decision shouldBe
                SykmeldingVarselDecision.Cancel(CancellationReason.WRONG_LEADER)
            result.effect shouldBe SykmeldingVarselEffect.CANCELLED
            val row = queue.rows.values.single()
            row.cancelledWith shouldBe CancellationReason.WRONG_LEADER
        }

        test("en svarkorrigering om feil leder oppretter aldri en rad") {
            val result =
                useCase().execute(command(erSvarOppdatering = true, nyNarmesteLeder = JaNei.JA))

            result.effect shouldBe SykmeldingVarselEffect.NOTHING_TO_CANCEL
            queue.rows.size shouldBe 0
        }

        test("med lagring slått av lagres og endres ingenting, men beslutningen telles") {
            useCase(storageEnabled = true).execute(command())

            val schedule = useCase(storageEnabled = false).execute(command(sykmeldingId = "annen"))
            val cancel =
                useCase(storageEnabled = false).execute(
                    command(erSvarOppdatering = true, riktigNarmesteLeder = JaNei.NEI),
                )

            schedule.decision shouldBe SykmeldingVarselDecision.Schedule
            schedule.effect shouldBe SykmeldingVarselEffect.STORAGE_DISABLED
            cancel.decision shouldBe
                SykmeldingVarselDecision.Cancel(CancellationReason.WRONG_LEADER)
            cancel.effect shouldBe SykmeldingVarselEffect.STORAGE_DISABLED
            queue.rows.keys shouldBe setOf(SYKMELDING_ID)
            val row = queue.rows.values.single()
            row.cancelledWith shouldBe null
            metrics.results.drop(1) shouldBe listOf(schedule, cancel)
        }

        context("klassifiserer sykefraværet som et anslag") {
            listOf(
                fom to SykefravaerClassification.FIRST,
                fom.minusDays(20) to SykefravaerClassification.EXTENSION,
                null to SykefravaerClassification.UNKNOWN,
            ).forEach { (startdato, expected) ->
                test("startdato $startdato gir $expected") {
                    startdatoer.clear()
                    startdato?.let { startdatoer[FNR] = it }

                    useCase().execute(command()).classification shouldBe expected
                }
            }

            test("svarkorrigeringer klassifiseres ikke") {
                useCase().execute(command(erSvarOppdatering = true)).classification shouldBe
                    SykefravaerClassification.NOT_APPLICABLE
            }
        }

        context("innstillinger") {
            listOf(Duration.ZERO, Duration.ofHours(-1), Duration.ofDays(90)).forEach { maxAge ->
                test("avviser maksalder $maxAge") {
                    val settings = runCatching { NarmestelederVarselSettings(true, maxAge) }
                    settings.isFailure shouldBe true
                }
            }
        }
    })

private fun command(
    sykmeldingId: String = SYKMELDING_ID,
    statusEvent: String = "SENDT",
    eventTimestamp: Instant = now.minus(Duration.ofHours(1)),
    erSvarOppdatering: Boolean = false,
    riktigNarmesteLeder: JaNei? = null,
    nyNarmesteLeder: JaNei? = null,
) = ScheduleSykmeldingVarselCommand(
    hendelse =
        SendtSykmeldingHendelse(
            sykmeldingId = sykmeldingId,
            statusEvent = statusEvent,
            eventTimestamp = eventTimestamp,
            erSvarOppdatering = erSvarOppdatering,
            riktigNarmesteLeder = riktigNarmesteLeder,
            nyNarmesteLeder = nyNarmesteLeder,
        ),
    fnr = FNR,
    orgnummer = ORGNUMMER,
    tidligsteFom = fom,
)

class FakeSykmeldingVarselQueue : SykmeldingVarselQueue {
    data class Row(
        val varsel: NewSykmeldingVarsel,
        val cancelledWith: CancellationReason? = null,
    )

    val rows = linkedMapOf<String, Row>()

    override suspend fun schedule(varsel: NewSykmeldingVarsel): Boolean {
        if (varsel.sykmeldingId in rows) return false
        rows[varsel.sykmeldingId] = Row(varsel)
        return true
    }

    override suspend fun cancelPending(
        sykmeldingId: String,
        reason: CancellationReason,
        now: Instant,
    ): Boolean {
        val row = rows[sykmeldingId] ?: return false
        if (row.cancelledWith != null) return false
        rows[sykmeldingId] = row.copy(cancelledWith = reason)
        return true
    }
}

class RecordingMetrics : ScheduleSykmeldingVarselMetrics {
    val results = mutableListOf<ScheduleSykmeldingVarselResult>()

    override fun recordDecision(result: ScheduleSykmeldingVarselResult) {
        results += result
    }
}
