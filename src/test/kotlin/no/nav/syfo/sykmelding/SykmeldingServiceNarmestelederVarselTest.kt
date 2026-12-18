package no.nav.syfo.sykmelding

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import no.nav.syfo.common.kafka.createCommonKafkaService
import no.nav.syfo.narmesteleder.createNarmestelederLeesahKafkaMessage
import no.nav.syfo.narmesteleder.db.NarmestelederDb
import no.nav.syfo.narmesteledervarsel.application.NewSykmeldingVarsel
import no.nav.syfo.narmesteledervarsel.application.SykmeldingVarselQueue
import no.nav.syfo.narmesteledervarsel.infrastructure.ExposedSykmeldingVarselQueue
import no.nav.syfo.pdl.exceptions.PdlPersonoppslagFailedException
import no.nav.syfo.pdl.model.Navn
import no.nav.syfo.pdl.model.PdlPerson
import no.nav.syfo.pdl.service.PdlPersonService
import no.nav.syfo.syketilfelle.client.SyfoSyketilfelleClient
import no.nav.syfo.sykmelding.db.SykmeldingDb
import no.nav.syfo.sykmelding.kafka.model.SendtSykmeldingKafkaMessage
import no.nav.syfo.sykmelding.model.sykmelding.arbeidsgiver.AktivitetIkkeMuligAGDTO
import no.nav.syfo.sykmelding.model.sykmelding.arbeidsgiver.SykmeldingsperiodeAGDTO
import no.nav.syfo.sykmelding.model.sykmelding.model.PeriodetypeDTO
import no.nav.syfo.sykmelding.model.sykmeldingstatus.BrukerSvarDTO
import no.nav.syfo.sykmelding.model.sykmeldingstatus.SporsmalSvarDTO
import no.nav.syfo.util.TestDb
import no.nav.syfo.util.narmestelederVarselStatuses
import no.nav.syfo.util.objectMapper
import no.nav.syfo.util.testScheduleSykmeldingVarselUseCase
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.ConsumerRecords
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.consumer.OffsetAndMetadata
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.errors.WakeupException
import java.time.Duration
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertFailsWith

class SykmeldingServiceNarmestelederVarselTest :
    FunSpec({
        val pdlPersonService = mockk<PdlPersonService>()
        val syfoSyketilfelleClient = mockk<SyfoSyketilfelleClient>()
        val sykmeldingService =
            SykmeldingService(
                SykmeldingDb(TestDb.database),
                pdlPersonService,
                syfoSyketilfelleClient,
                "prod-gcp",
                testScheduleSykmeldingVarselUseCase(),
            )

        beforeEach {
            TestDb.clearAllData()
            clearMocks(pdlPersonService, syfoSyketilfelleClient)
            coEvery { pdlPersonService.getPerson(any()) } returns
                PdlPerson(Navn("Syk", null, "Sykesen"))
            coEvery { syfoSyketilfelleClient.finnStartdato(any(), any()) } returns
                LocalDate.now().minusDays(2)
            NarmestelederDb(TestDb.database)
                .insertOrUpdate(createNarmestelederLeesahKafkaMessage(UUID.randomUUID()))
        }

        test("en ny sendt sykmelding med aktiv leder lagrer ett varsel") {
            val sykmelding = getSendtSykmeldingKafkaMessage("sm-1")

            sykmeldingService.handleSendtSykmeldingKafkaMessage("sm-1", sykmelding)
            sykmeldingService.handleSendtSykmeldingKafkaMessage("sm-1", sykmelding)

            narmestelederVarselStatuses() shouldBe mapOf("sm-1" to "READY")
        }

        test("en svarkorrigering lagrer aldri et nytt varsel") {
            val korrigering = getSendtSykmeldingKafkaMessage("sm-1").korrigering()

            sykmeldingService.handleSendtSykmeldingKafkaMessage("sm-1", korrigering)

            narmestelederVarselStatuses() shouldBe emptyMap()
        }

        test("en utdatert sykmelding vurderes ikke for varsel") {
            sykmeldingService.handleSendtSykmeldingKafkaMessage("sm-1", utdatertSykmelding("sm-1"))

            narmestelederVarselStatuses() shouldBe emptyMap()
        }

        test("korrigering om feil leder kansellerer varselet selv om vanlig flyt feiler") {
            sykmeldingService.handleSendtSykmeldingKafkaMessage(
                "sm-1",
                getSendtSykmeldingKafkaMessage("sm-1"),
            )
            coEvery { pdlPersonService.getPerson(any()) } throws
                PdlPersonoppslagFailedException("feil", retryable = true)

            assertFailsWith<PdlPersonoppslagFailedException> {
                sykmeldingService.handleSendtSykmeldingKafkaMessage(
                    "sm-1",
                    getSendtSykmeldingKafkaMessage("sm-1").korrigering(riktigNarmesteLeder = "NEI"),
                )
            }

            narmestelederVarselStatuses() shouldBe mapOf("sm-1" to "CANCELLED")
        }

        test("korrigering om feil leder kansellerer varselet selv om sykmeldingen er utdatert") {
            sykmeldingService.handleSendtSykmeldingKafkaMessage(
                "sm-1",
                getSendtSykmeldingKafkaMessage("sm-1"),
            )

            sykmeldingService.handleSendtSykmeldingKafkaMessage(
                "sm-1",
                utdatertSykmelding("sm-1").korrigering(riktigNarmesteLeder = "NEI"),
            )

            narmestelederVarselStatuses() shouldBe mapOf("sm-1" to "CANCELLED")
        }

        test("feilet lagring av varsel committer ikke offset, og replay lagrer ett varsel") {
            val topic = "teamsykmelding.syfo-sendt-sykmelding"
            val partition = TopicPartition(topic, 0)
            val sykmelding = objectMapper.writeValueAsString(getSendtSykmeldingKafkaMessage("sm-1"))
            val record = ConsumerRecord(topic, 0, 0, "sm-1", sykmelding)
            val records = ConsumerRecords(mapOf(partition to listOf(record)))
            val kafkaConsumer = mockk<KafkaConsumer<String, String>>(relaxed = true)
            var pollCount = 0
            every { kafkaConsumer.poll(any<Duration>()) } answers {
                if (pollCount++ < 2) records else throw WakeupException()
            }
            var sykmeldingLagretEtterFeil = false
            var varselEtterFeil: Map<String, String>? = null
            every { kafkaConsumer.unsubscribe() } answers {
                sykmeldingLagretEtterFeil = TestDb.getSykmelding("sm-1") != null
                varselEtterFeil = narmestelederVarselStatuses()
            }
            var varselVedCommit: Map<String, String>? = null
            every {
                kafkaConsumer.commitSync(any<Map<TopicPartition, OffsetAndMetadata>>())
            } answers { varselVedCommit = narmestelederVarselStatuses() }
            val service =
                createCommonKafkaService(
                    kafkaConsumer,
                    sykmeldingService =
                        sykmeldingServiceMedFeilendeForsteLagring(
                            pdlPersonService,
                            syfoSyketilfelleClient,
                        ),
                    restartDelay = kotlin.time.Duration.ZERO,
                )

            runBlocking { service.startConsumer() }

            sykmeldingLagretEtterFeil shouldBe true
            varselEtterFeil shouldBe emptyMap()
            varselVedCommit shouldBe mapOf("sm-1" to "READY")
            verify(exactly = 1) {
                kafkaConsumer.commitSync(mapOf(partition to OffsetAndMetadata(1)))
            }
            verify(exactly = 1) {
                kafkaConsumer.commitSync(any<Map<TopicPartition, OffsetAndMetadata>>())
            }
        }
    })

private fun SendtSykmeldingKafkaMessage.korrigering(riktigNarmesteLeder: String? = null) =
    copy(
        event =
            event.copy(
                erSvarOppdatering = true,
                brukerSvar =
                    riktigNarmesteLeder?.let {
                        BrukerSvarDTO(SporsmalSvarDTO("Er dette riktig leder?", it))
                    },
            ),
    )

private fun utdatertSykmelding(sykmeldingId: String) =
    getSendtSykmeldingKafkaMessage(
        sykmeldingId,
        perioder =
            listOf(
                SykmeldingsperiodeAGDTO(
                    LocalDate.now().minusMonths(6),
                    LocalDate.now().minusMonths(5),
                    null,
                    null,
                    null,
                    PeriodetypeDTO.AKTIVITET_IKKE_MULIG,
                    AktivitetIkkeMuligAGDTO(null),
                    false,
                ),
            ),
    )

private fun sykmeldingServiceMedFeilendeForsteLagring(
    pdlPersonService: PdlPersonService,
    syfoSyketilfelleClient: SyfoSyketilfelleClient,
): SykmeldingService {
    val queue = ExposedSykmeldingVarselQueue(TestDb.exposedDatabase)
    var attempts = 0
    val feilerForsteGang =
        object : SykmeldingVarselQueue by queue {
            override suspend fun schedule(varsel: NewSykmeldingVarsel): Boolean {
                if (attempts++ == 0) throw IllegalStateException("Simulert databasefeil")
                return queue.schedule(varsel)
            }
        }
    return SykmeldingService(
        SykmeldingDb(TestDb.database),
        pdlPersonService,
        syfoSyketilfelleClient,
        "prod-gcp",
        testScheduleSykmeldingVarselUseCase(queue = feilerForsteGang),
    )
}
