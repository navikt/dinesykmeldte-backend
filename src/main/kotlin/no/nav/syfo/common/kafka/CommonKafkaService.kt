package no.nav.syfo.common.kafka

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import no.nav.syfo.Environment
import no.nav.syfo.application.ApplicationState
import no.nav.syfo.application.metrics.KAFKA_CONSUMER_RESTART_COUNTER
import no.nav.syfo.hendelser.HendelserService
import no.nav.syfo.narmesteleder.NarmestelederService
import no.nav.syfo.pdl.exceptions.NameNotFoundInPdlException
import no.nav.syfo.pdl.exceptions.PdlPersonoppslagFailedException
import no.nav.syfo.soknad.SoknadService
import no.nav.syfo.sykmelding.SykmeldingService
import no.nav.syfo.util.logger
import org.apache.kafka.clients.consumer.CloseOptions
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.consumer.OffsetAndMetadata
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.errors.WakeupException
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

class CommonKafkaService(
    private val kafkaConsumer: KafkaConsumer<String, String>,
    private val applicationState: ApplicationState,
    private val environment: Environment,
    private val narmestelederService: NarmestelederService,
    private val sykmeldingService: SykmeldingService,
    private val soknadService: SoknadService,
    private val hendelserService: HendelserService,
    private val restartDelay: Duration = 10.seconds,
) {
    private var lastLogTime = Clock.System.now().toEpochMilliseconds()
    private val logTimer = 60_000L
    private val log = logger()

    fun kafkaWakeup() = kafkaConsumer.wakeup()

    suspend fun startConsumer() =
        coroutineScope {
            try {
                while (isActive) {
                    try {
                        val topics = determineTopics()
                        log.info("Starting consuming topics: $topics")

                        kafkaConsumer.subscribe(topics)
                        start()
                    } catch (ex: WakeupException) {
                        log.info("Kafka consumer received wakeup signal, shutting down")
                        break
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: PdlPersonoppslagFailedException) {
                        restartConsumerAfterFailure()
                    } catch (ex: Exception) {
                        log.warn(
                            "Error running kafka consumer, unsubscribing and waiting 10 seconds for retry",
                            ex,
                        )
                        restartConsumerAfterFailure()
                    }
                }
            } finally {
                try {
                    kafkaConsumer.close(CloseOptions.timeout(3.seconds.toJavaDuration()))
                } catch (ex: Exception) {
                    log.warn("Error closing kafka consumer during shutdown", ex)
                }
            }
        }

    private suspend fun restartConsumerAfterFailure() {
        kafkaConsumer.unsubscribe()
        KAFKA_CONSUMER_RESTART_COUNTER.inc()
        delay(restartDelay)
    }

    private fun determineTopics(): List<String> {
        val topics =
            mutableListOf(
                environment.sendtSykmeldingTopic,
                environment.sykepengesoknadTopic,
                environment.hendelserTopic,
            )
        if (environment.consumeTeamsykmeldingNlLeesahTopic) {
            topics.add(environment.narmestelederLeesahTopic)
        }
        if (environment.consumeTeamEsyfoNlLeesahTopic) {
            topics.add(environment.syfoNarmestelederLeesahTopic)
        }
        return topics
    }

    private fun consumingBothLeesahTopics(): Boolean =
        environment.consumeTeamsykmeldingNlLeesahTopic && environment.consumeTeamEsyfoNlLeesahTopic

    private suspend fun start() {
        var processedMessages = 0
        while (applicationState.ready) {
            val records = kafkaConsumer.poll(10.seconds.toJavaDuration())
            records.forEach {
                try {
                    when (it.topic()) {
                        environment.narmestelederLeesahTopic -> {
                            narmestelederService.updateNl(
                                record = it,
                                incrementMetrics = true,
                            )
                            log.info(
                                "Recieved message on ${environment.narmestelederLeesahTopic}",
                            )
                        }

                        environment.syfoNarmestelederLeesahTopic -> {
                            narmestelederService.updateNl(
                                record = it,
                                incrementMetrics = !consumingBothLeesahTopics(),
                            )
                            log.info(
                                "Recieved message on ${environment.syfoNarmestelederLeesahTopic}",
                            )
                        }

                        environment.sendtSykmeldingTopic -> {
                            sykmeldingService.handleSendtSykmeldingKafkaMessage(it)
                        }

                        environment.sykepengesoknadTopic -> {
                            soknadService.handleSykepengesoknad(it)
                        }

                        environment.hendelserTopic -> {
                            hendelserService.handleHendelse(it)
                        }

                        else -> {
                            throw IllegalStateException(
                                "Har mottatt melding på ukjent topic: ${it.topic()}",
                            )
                        }
                    }
                } catch (ex: NameNotFoundInPdlException) {
                    log.warn(
                        "Could not find name in PDL skipping, topic ${it.topic()}: partition: ${it.partition()} offset: ${it.offset()}",
                    )
                }
                // Commit only after the record is fully processed or intentionally skipped.
                val partition = TopicPartition(it.topic(), it.partition())
                kafkaConsumer.commitSync(mapOf(partition to OffsetAndMetadata(it.offset() + 1)))
            }
            processedMessages += records.count()
            processedMessages = logProcessedMessages(processedMessages)
        }
    }

    private fun logProcessedMessages(processedMessages: Int): Int {
        val currentLogTime = Clock.System.now().toEpochMilliseconds()
        if (processedMessages > 0 && currentLogTime - lastLogTime > logTimer) {
            log.info("Processed $processedMessages messages")
            lastLogTime = currentLogTime
            return 0
        }
        return processedMessages
    }
}
