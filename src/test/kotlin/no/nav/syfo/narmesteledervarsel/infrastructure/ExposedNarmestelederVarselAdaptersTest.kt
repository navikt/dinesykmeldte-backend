package no.nav.syfo.narmesteledervarsel.infrastructure

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import no.nav.syfo.narmesteleder.createNarmestelederLeesahKafkaMessage
import no.nav.syfo.narmesteleder.db.NarmestelederDb
import no.nav.syfo.narmesteledervarsel.application.NewSykmeldingVarsel
import no.nav.syfo.narmesteledervarsel.application.SendtSykmelding
import no.nav.syfo.narmesteledervarsel.domain.CancellationReason
import no.nav.syfo.sykmelding.db.SykmeldingDb
import no.nav.syfo.sykmelding.db.SykmeldtDbModel
import no.nav.syfo.util.TestDb
import no.nav.syfo.util.createSykmeldingDbModel
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID

class ExposedNarmestelederVarselAdaptersTest :
    FunSpec({
        val queue = ExposedSykmeldingVarselQueue(TestDb.exposedDatabase)
        val now = Instant.now().truncatedTo(ChronoUnit.MICROS)
        val eventTimestamp = now.minusSeconds(3600)

        beforeEach { TestDb.clearAllData() }

        context("varselkø") {
            test("lagrer én READY-rad med uendret hendelsestid, også ved replay") {
                queue.schedule(NewSykmeldingVarsel("sm-1", eventTimestamp, now)) shouldBe true
                val replay = NewSykmeldingVarsel("sm-1", eventTimestamp, now.plusSeconds(5))
                queue.schedule(replay) shouldBe false

                varselRows() shouldBe listOf(VarselRow("sm-1", "READY", eventTimestamp, null))
                payloadKeys() shouldBe listOf("eventTimestamp")
            }

            test("kansellerer en ventende rad") {
                queue.schedule(NewSykmeldingVarsel("sm-1", eventTimestamp, now))

                queue.cancelPending("sm-1", CancellationReason.WRONG_LEADER, now) shouldBe true

                varselRows() shouldBe
                    listOf(VarselRow("sm-1", "CANCELLED", eventTimestamp, "WRONG_LEADER"))
            }

            test("kansellerer en CLAIMED-rad og fjerner claim") {
                queue.schedule(NewSykmeldingVarsel("sm-1", eventTimestamp, now))
                setClaimed("sm-1")

                queue.cancelPending("sm-1", CancellationReason.WRONG_LEADER, now) shouldBe true

                varselRows().single().status shouldBe "CANCELLED"
            }

            test("kansellering oppretter aldri en rad og endrer ikke en sendt rad") {
                queue.cancelPending("ukjent", CancellationReason.WRONG_LEADER, now) shouldBe false
                queue.schedule(NewSykmeldingVarsel("sm-1", eventTimestamp, now))
                setSent("sm-1")

                queue.cancelPending("sm-1", CancellationReason.WRONG_LEADER, now) shouldBe false

                varselRows().map { it.sykmeldingId to it.status } shouldBe listOf("sm-1" to "SENT")
            }
        }

        context("oppslag") {
            val narmesteledere = ExposedActiveNarmestelederLookup(TestDb.exposedDatabase)
            val sykefravaerStart = ExposedSykefravaerStartLookup(TestDb.exposedDatabase)
            val sykmeldinger = ExposedSendtSykmeldingLookup(TestDb.exposedDatabase)

            test("finner aktiv leder bare for samme fnr og orgnummer") {
                NarmestelederDb(TestDb.database).insertOrUpdate(
                    createNarmestelederLeesahKafkaMessage(
                        UUID.randomUUID(),
                        orgnummer = "111",
                        fnr = "fnr-1",
                    ),
                )

                narmesteledere.hasActiveNarmesteleder("fnr-1", "111") shouldBe true
                narmesteledere.hasActiveNarmesteleder("fnr-1", "222") shouldBe false
                narmesteledere.hasActiveNarmesteleder("fnr-2", "111") shouldBe false
            }

            test("leser fnr og orgnummer for en lagret sykmelding") {
                SykmeldingDb(TestDb.database).insertOrUpdateSykmelding(
                    createSykmeldingDbModel("sm-1", pasientFnr = "fnr-1", orgnummer = "111"),
                )

                sykmeldinger.find("sm-1") shouldBe SendtSykmelding("fnr-1", "111")
                sykmeldinger.find("slettet") shouldBe null
            }

            test("leser startdato for sykefraværet") {
                val startdato = LocalDate.parse("2026-01-05")
                SykmeldingDb(TestDb.database).insertOrUpdateSykmeldt(
                    SykmeldtDbModel("fnr-1", "Navn", startdato, startdato.plusDays(10), null),
                )

                sykefravaerStart.startdatoSykefravaer("fnr-1") shouldBe startdato
                sykefravaerStart.startdatoSykefravaer("fnr-2") shouldBe null
            }
        }
    })

private data class VarselRow(
    val sykmeldingId: String,
    val status: String,
    val eventTimestamp: Instant,
    val cancellationReason: String?,
    val externalRef: String = sykmeldingId,
)

private fun varselRows(): List<VarselRow> =
    TestDb.database.connection.use { connection ->
        connection
            .prepareStatement(
                "SELECT dedup_key, external_ref, status, cancellation_reason, " +
                    "payload->>'eventTimestamp' AS event_timestamp FROM outbox " +
                    "WHERE message_type = 'NARMESTELEDER_SYKMELDING_VARSEL'",
            ).use { ps ->
                ps.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                VarselRow(
                                    rs.getString("dedup_key"),
                                    rs.getString("status"),
                                    Instant.parse(rs.getString("event_timestamp")),
                                    rs.getString("cancellation_reason"),
                                    rs.getString("external_ref"),
                                ),
                            )
                        }
                    }
                }
            }
    }

private fun payloadKeys(): List<String> =
    TestDb.database.connection.use { connection ->
        connection
            .prepareStatement("SELECT jsonb_object_keys(payload) AS key FROM outbox")
            .use { ps ->
                ps.executeQuery().use { rs ->
                    buildList { while (rs.next()) add(rs.getString("key")) }
                }
            }
    }

private fun setClaimed(sykmeldingId: String) =
    updateVarsel(
        "UPDATE outbox SET status = 'CLAIMED', " +
            "claim_token = '${UUID.randomUUID()}', lease_until = now() + interval '1 minute' " +
            "WHERE dedup_key = ?",
        sykmeldingId,
    )

private fun setSent(sykmeldingId: String) =
    updateVarsel(
        "UPDATE outbox SET status = 'SENT', completed_at = now() " +
            "WHERE dedup_key = ?",
        sykmeldingId,
    )

private fun updateVarsel(
    sql: String,
    sykmeldingId: String,
) = TestDb.database.connection.use { connection ->
    connection.prepareStatement(sql).use { ps ->
        ps.setString(1, sykmeldingId)
        ps.executeUpdate()
    }
    connection.commit()
}
