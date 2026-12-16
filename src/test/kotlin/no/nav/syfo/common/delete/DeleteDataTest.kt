package no.nav.syfo.common.delete

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.prometheus.client.CollectorRegistry
import no.nav.syfo.application.metrics.HENDELSE_CLEANUP_CANDIDATES
import no.nav.syfo.application.metrics.HENDELSE_CLEANUP_DEFERRED
import no.nav.syfo.application.metrics.HENDELSE_CLEANUP_UNRESOLVED_RUNS
import no.nav.syfo.azuread.AccessTokenRequestFailedException
import no.nav.syfo.hendelser.db.HendelseDbModel
import no.nav.syfo.pdl.service.IdenterFixture
import no.nav.syfo.pdl.service.bolk
import no.nav.syfo.pdl.service.element
import no.nav.syfo.pdl.service.entry
import no.nav.syfo.sykmelding.db.SykmeldingDb
import no.nav.syfo.sykmelding.db.SykmeldtDbModel
import no.nav.syfo.util.TestDb
import no.nav.syfo.util.insertHendelse
import java.net.SocketTimeoutException
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import javax.net.ssl.SSLHandshakeException

class DeleteDataTest :
    FunSpec({
        val db = DeleteDataDb(TestDb.database)
        afterEach { TestDb.clearAllData() }

        test("skips PDL when only expired and exact matches exist") {
            insert("expired", expiry = OffsetDateTime.now().minusDays(1))
            insert("exact")
            sykmeldt("exact")
            IdenterFixture().use { pdl ->
                DeleteDataUseCase(db, pdl.service).execute().deletedHendelser shouldBe 1
                coVerify(exactly = 0) { pdl.tokens.getAccessToken(any()) }
                TestDb.getHendelse("exact")?.pasientFnr shouldBe "exact"
            }
        }

        test("retries only unresolved lookups and counts deferred rows once per run") {
            insert("unknown")
            insert("also-unknown", "unknown")
            insert("partial")
            insert("recovered")
            val runs = HENDELSE_CLEANUP_UNRESOLVED_RUNS.get()
            val candidates = HENDELSE_CLEANUP_CANDIDATES.get()
            val notFound = HENDELSE_CLEANUP_DEFERRED.labels("not_found")
            val incomplete = HENDELSE_CLEANUP_DEFERRED.labels("pdl_incomplete")
            val beforeUnknown = notFound.get()
            val beforeIncomplete = incomplete.get()
            IdenterFixture().use { pdl ->
                pdl.response = { batch ->
                    val elements = mutableListOf<String>()
                    if ("unknown" in batch) elements.add(element("unknown", "not_found"))
                    if ("recovered" in batch && pdl.requests == 1) {
                        elements.add(element("recovered", "server_error"))
                    } else if ("recovered" in batch) {
                        elements.add(
                            element("recovered", entries = listOf(entry("recovered", false))),
                        )
                    }
                    elements.add(
                        element("partial", entries = listOf(entry("partial", false), "null")),
                    )
                    bolk(*elements.toTypedArray())
                }
                DeleteDataUseCase(db, pdl.service).execute().deletedHendelser shouldBe 1
                pdl.batches.map { it.toSet() } shouldBe
                    listOf(
                        setOf("unknown", "partial", "recovered"),
                        setOf("recovered"),
                    )
                TestDb.getHendelse("recovered") shouldBe null
                TestDb.getHendelse("partial")?.pasientFnr shouldBe "partial"
                TestDb.getHendelse("unknown")?.pasientFnr shouldBe "unknown"
                HENDELSE_CLEANUP_CANDIDATES.get() shouldBe candidates + 4
                notFound.get() shouldBe beforeUnknown + 2
                incomplete.get() shouldBe beforeIncomplete + 1
                CollectorRegistry.defaultRegistry.getSampleValue(
                    "dinesykmeldte_backend_hendelse_cleanup_unresolved_runs_total",
                ) shouldBe runs + 1
            }
        }

        test("a failed token budget does not prevent a later batch from completing") {
            repeat(101) { insert("candidate-$it") }
            IdenterFixture().use { pdl ->
                var attempts = 0
                coEvery { pdl.tokens.getAccessToken(any()) } coAnswers {
                    if (++attempts <= 3) throw AccessTokenRequestFailedException(503)
                    "token"
                }

                pdl.response = { batch ->
                    val ident = batch.single()
                    bolk(element(ident, entries = listOf(entry(ident, false))))
                }
                DeleteDataUseCase(db, pdl.service).execute().deletedHendelser shouldBe 1
                pdl.batches.single().size shouldBe 1
            }
        }

        test("TLS handshake failures at either boundary retain hendelser without retries") {
            insert("old")
            IdenterFixture().use { pdl ->
                val cleanup = DeleteDataUseCase(db, pdl.service)
                coEvery { pdl.tokens.getAccessToken(any()) } throws SSLHandshakeException("test")
                cleanup.execute().deletedHendelser shouldBe 0
                coVerify(exactly = 1) { pdl.tokens.getAccessToken(any()) }

                coEvery { pdl.tokens.getAccessToken(any()) } returns "token"
                pdl.failure = SSLHandshakeException("test")
                cleanup.execute().deletedHendelser shouldBe 0
                pdl.requests shouldBe 1
                TestDb.getHendelse("old")?.pasientFnr shouldBe "old"
            }
        }

        test("permanent token and GraphQL errors defer deletion without immediate retries") {
            insert("old")
            IdenterFixture().use { pdl ->
                val cleanup = DeleteDataUseCase(db, pdl.service)
                coEvery { pdl.tokens.getAccessToken(any()) } throws
                    AccessTokenRequestFailedException(401)
                cleanup.execute().deletedHendelser shouldBe 0
                coVerify(exactly = 1) { pdl.tokens.getAccessToken(any()) }

                coEvery { pdl.tokens.getAccessToken(any()) } returns "token"
                pdl.response = {
                    val found = element("old", entries = listOf(entry("old", false)))
                    """{"data":{"hentIdenterBolk":[$found]},
                       "errors":[{"extensions":{"code":"unauthorized"}}]}"""
                }
                cleanup.execute().deletedHendelser shouldBe 0
                pdl.requests shouldBe 1
                TestDb.getHendelse("old")?.pasientFnr shouldBe "old"
            }
        }

        test("retains old hendelser through timeouts and retries them on the next run") {
            insert("old")
            IdenterFixture().use { pdl ->
                val cleanup = DeleteDataUseCase(db, pdl.service)
                pdl.failure = SocketTimeoutException()
                cleanup.execute().deletedHendelser shouldBe 0
                pdl.requests shouldBe 3
                TestDb.getHendelse("old")?.pasientFnr shouldBe "old"
                pdl.failure = null
                pdl.response = { bolk(element("old", entries = listOf(entry("old", false)))) }
                cleanup.execute().deletedHendelser shouldBe 1
            }
        }

        test("rechecks sykmeldt after lookup and only deletes originally selected hendelser") {
            insert("old")
            insert("missing")
            insert("exact")
            sykmeldt("exact")
            IdenterFixture().use { pdl ->
                pdl.response = {
                    sykmeldt("current")
                    insert("new", "missing")
                    bolk(
                        element(
                            "old",
                            entries = listOf(entry("current", false), entry("old", true)),
                        ),
                        element("missing", entries = listOf(entry("missing", false))),
                    )
                }
                val cleanup = DeleteDataUseCase(db, pdl.service)
                cleanup.execute().deletedHendelser shouldBe 1
                pdl.batches.single().toSet() shouldBe setOf("old", "missing")
                TestDb.getHendelse("old")?.pasientFnr shouldBe "old"
                TestDb.getHendelse("missing") shouldBe null
                TestDb.getHendelse("new")?.pasientFnr shouldBe "missing"
            }
        }

        test("ordinary cleanup deletes only expired hendelser before ident lookup") {
            insert("expired", expiry = OffsetDateTime.now().minusDays(1))
            insert("old")
            insert("future", expiry = OffsetDateTime.now().plusDays(1))

            db
                .deleteOldData(
                    LocalDate.now().minusMonths(4),
                    Instant.now(),
                ).deletedHendelser shouldBe
                1
            TestDb.getHendelse("expired") shouldBe null
            TestDb.getHendelse("old")?.pasientFnr shouldBe "old"
            TestDb.getHendelse("future")?.pasientFnr shouldBe "future"
        }
    })

private fun sykmeldt(ident: String) {
    val today = LocalDate.now()
    SykmeldingDb(TestDb.database).insertOrUpdateSykmeldt(
        SykmeldtDbModel(ident, "Test", today, today, today),
    )
}

private fun insert(
    id: String,
    ident: String = id,
    expiry: OffsetDateTime? = null,
) {
    TestDb.database.insertHendelse(
        HendelseDbModel(
            id = id,
            hendelseId = UUID.randomUUID(),
            pasientFnr = ident,
            orgnummer = "org",
            oppgavetype = "HENDELSE_X",
            lenke = null,
            tekst = null,
            timestamp = OffsetDateTime.now().minusYears(1),
            utlopstidspunkt = expiry,
            ferdigstilt = true,
            ferdigstiltTimestamp = OffsetDateTime.now().minusMonths(6),
        ),
    )
}
