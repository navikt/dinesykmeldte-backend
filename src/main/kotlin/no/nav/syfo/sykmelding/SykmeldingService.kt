package no.nav.syfo.sykmelding

import com.fasterxml.jackson.module.kotlin.readValue
import kotlinx.coroutines.CancellationException
import no.nav.syfo.application.metrics.SYKMELDING_TOPIC_ACTION_COUNTER
import no.nav.syfo.application.metrics.SYKMELDING_TOPIC_COUNTER
import no.nav.syfo.narmesteledervarsel.application.ScheduleSykmeldingVarselCommand
import no.nav.syfo.narmesteledervarsel.application.ScheduleSykmeldingVarselUseCase
import no.nav.syfo.narmesteledervarsel.domain.JaNei
import no.nav.syfo.narmesteledervarsel.domain.SendtSykmeldingHendelse
import no.nav.syfo.narmesteledervarsel.infrastructure.NarmestelederVarselMetrics
import no.nav.syfo.narmesteledervarsel.infrastructure.SykmeldingVarselNotEvaluatedReason
import no.nav.syfo.pdl.exceptions.NameNotFoundInPdlException
import no.nav.syfo.pdl.exceptions.PdlPersonoppslagFailedException
import no.nav.syfo.pdl.model.formatName
import no.nav.syfo.pdl.service.PdlPersonService
import no.nav.syfo.syketilfelle.client.SyfoSyketilfelleClient
import no.nav.syfo.syketilfelle.client.SyketilfelleNotFoundException
import no.nav.syfo.sykmelding.db.SykmeldingDb
import no.nav.syfo.sykmelding.db.SykmeldingInfo
import no.nav.syfo.sykmelding.db.SykmeldtDbModel
import no.nav.syfo.sykmelding.kafka.model.SendtSykmeldingKafkaMessage
import no.nav.syfo.sykmelding.model.SykmeldingMapper.Companion.toSykmeldingDbModel
import no.nav.syfo.sykmelding.model.sykmelding.arbeidsgiver.SykmeldingsperiodeAGDTO
import no.nav.syfo.sykmelding.model.sykmeldingstatus.ShortNameDTO
import no.nav.syfo.util.logger
import no.nav.syfo.util.objectMapper
import org.apache.kafka.clients.consumer.ConsumerRecord
import java.time.LocalDate

class SykmeldingService(
    private val sykmeldingDb: SykmeldingDb,
    private val pdlPersonService: PdlPersonService,
    private val syfoSyketilfelleClient: SyfoSyketilfelleClient,
    private val cluster: String,
    private val scheduleSykmeldingVarsel: ScheduleSykmeldingVarselUseCase,
) {
    private val log = logger()

    suspend fun handleSendtSykmeldingKafkaMessage(record: ConsumerRecord<String, String?>) {
        try {
            handleSendtSykmeldingKafkaMessage(
                record.key(),
                record.value()?.let { objectMapper.readValue<SendtSykmeldingKafkaMessage>(it) },
            )
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: NameNotFoundInPdlException) {
            if (cluster != "dev-gcp") {
                throw ex
            } else {
                log.info(
                    "Ignoring sykmelding when person is not found in pdl for sykmelding: ${record.key()}",
                )
            }
        } catch (ex: SyketilfelleNotFoundException) {
            if (cluster != "dev-gcp") {
                throw ex
            } else {
                log.info(
                    "Ignoring sykmelding when syketilfelle is not found in syfosyketilfelle for sykmelding: ${record.key()}",
                )
            }
        } catch (ex: PdlPersonoppslagFailedException) {
            SYKMELDING_TOPIC_ACTION_COUNTER.labels("error").inc()
            log.info("sykmelding_topic_action_counter.error")
            throw ex
        } catch (e: Exception) {
            log.error(
                "Noe gikk galt ved mottak av sendt sykmelding med id ${record.key()}. " +
                    "Exception type: ${e::class.java.simpleName}",
                e,
            )
            SYKMELDING_TOPIC_ACTION_COUNTER.labels("error").inc()
            log.info("sykmelding_topic_action_counter.error")
            throw e
        }
    }

    suspend fun handleSendtSykmeldingKafkaMessage(
        sykmeldingId: String,
        sykmelding: SendtSykmeldingKafkaMessage?,
    ) {
        val existingSykmelding = sykmeldingDb.getSykmeldingInfo(sykmeldingId)
        when (sykmelding) {
            null -> {
                deleteSykmelding(sykmeldingId, existingSykmelding)
                SYKMELDING_TOPIC_ACTION_COUNTER.labels("tombstone").inc()
                log.info("sykmelding_topic_action_counter.tombstone")
            }

            else -> {
                if (sykmelding.erSvarOppdatering) {
                    scheduleSykmeldingVarsel.execute(sykmelding.toVarselCommand())
                }
                handleSendtSykmelding(sykmelding, sykmeldingId, existingSykmelding)
            }
        }
        SYKMELDING_TOPIC_COUNTER.inc()
    }

    private suspend fun handleSendtSykmelding(
        sykmelding: SendtSykmeldingKafkaMessage,
        sykmeldingId: String,
        existingSykmelding: SykmeldingInfo?,
    ) {
        val sisteTom = finnSisteTom(sykmelding.sykmelding.sykmeldingsperioder)
        if (!sisteTom.isAfter(LocalDate.now().minusMonths(4))) {
            handleOutdatedSykmelding(sykmelding, existingSykmelding)
            return
        }

        if (sykmelding.event.arbeidsgiver == null) {
            throw IllegalStateException(
                "Mottatt sendt sykmelding uten arbeidsgiver, $sykmeldingId",
            )
        }

        sykmeldingDb.insertOrUpdateSykmelding(toSykmeldingDbModel(sykmelding, sisteTom))
        updateSykmeldtBeforeVarsel(sykmelding)

        if (!sykmelding.erSvarOppdatering) {
            scheduleSykmeldingVarsel.execute(sykmelding.toVarselCommand())
        }

        SYKMELDING_TOPIC_ACTION_COUNTER.labels("upsert").inc()
        log.info("sykmelding_topic_action_counter.upsert")
    }

    private suspend fun handleOutdatedSykmelding(
        sykmelding: SendtSykmeldingKafkaMessage,
        existingSykmelding: SykmeldingInfo?,
    ) {
        if (!sykmelding.erSvarOppdatering) {
            varselNotEvaluated(SykmeldingVarselNotEvaluatedReason.SYKMELDING_OUTDATED)
        }
        if (existingSykmelding != null) {
            deleteSykmelding(existingSykmelding.sykmeldingId, existingSykmelding)
            SYKMELDING_TOPIC_ACTION_COUNTER.labels("delete").inc()
            log.info("sykmelding_topic_action_counter.delete")
        }
    }

    private suspend fun updateSykmeldtBeforeVarsel(sykmelding: SendtSykmeldingKafkaMessage) {
        try {
            updateSykmeldt(sykmelding.kafkaMetadata.fnr)
        } catch (ex: NameNotFoundInPdlException) {
            if (!sykmelding.erSvarOppdatering) {
                varselNotEvaluated(SykmeldingVarselNotEvaluatedReason.NAME_NOT_FOUND_IN_PDL)
            }
            throw ex
        } catch (ex: SyketilfelleNotFoundException) {
            // Outside dev the record is retried, so it is not an intentional skip.
            if (!sykmelding.erSvarOppdatering && cluster == "dev-gcp") {
                varselNotEvaluated(SykmeldingVarselNotEvaluatedReason.SYKETILFELLE_NOT_FOUND)
            }
            throw ex
        }
    }

    private suspend fun deleteSykmelding(
        sykmeldingId: String,
        existingSykmelding: SykmeldingInfo?,
    ) {
        if (existingSykmelding != null) {
            log.info("Sletter sykmelding med id $sykmeldingId")
            sykmeldingDb.remove(sykmeldingId)
            updateSykmeldt(existingSykmelding.fnr)
        }
    }

    suspend fun updateSykmeldt(fnr: String) {
        val sykmeldingInfos = sykmeldingDb.getSykmeldingInfos(fnr)

        when (val latestSykmelding = sykmeldingInfos.maxByOrNull { it.latestTom }) {
            null -> {
                sykmeldingDb.deleteSykmeldt(fnr)
            }

            else -> {
                val person =
                    pdlPersonService.getPerson(fnr = fnr)

                val startdato =
                    syfoSyketilfelleClient.finnStartdato(
                        fnr = fnr,
                        sykmeldingId = latestSykmelding.sykmeldingId,
                    )

                sykmeldingDb.insertOrUpdateSykmeldt(
                    SykmeldtDbModel(
                        pasientFnr = fnr,
                        pasientNavn = person.navn.formatName(),
                        startdatoSykefravaer = startdato,
                        latestTom = latestSykmelding.latestTom,
                        sistOppdatert = LocalDate.now(),
                    ),
                )
            }
        }
    }

    private fun varselNotEvaluated(reason: SykmeldingVarselNotEvaluatedReason) =
        NarmestelederVarselMetrics.recordNotEvaluated(reason)

    fun getActiveSendtSykmeldingsperioder(
        fnr: String,
        orgnummer: String,
    ): Boolean {
        val antallSykmeldinger =
            sykmeldingDb.getActiveSendtSykmeldingsperioder(fnr, orgnummer)?.firstOrNull()

        return antallSykmeldinger != null && antallSykmeldinger > 0
    }

    private fun finnSisteTom(perioder: List<SykmeldingsperiodeAGDTO>): LocalDate =
        perioder.maxByOrNull { it.tom }?.tom
            ?: throw IllegalStateException("Skal ikke kunne ha periode uten tom")
}

private val SendtSykmeldingKafkaMessage.erSvarOppdatering: Boolean
    get() = event.erSvarOppdatering == true

private fun SendtSykmeldingKafkaMessage.toVarselCommand() =
    ScheduleSykmeldingVarselCommand(
        hendelse =
            SendtSykmeldingHendelse(
                sykmeldingId = event.sykmeldingId,
                statusEvent = event.statusEvent,
                eventTimestamp = event.timestamp.toInstant(),
                erSvarOppdatering = erSvarOppdatering,
                riktigNarmesteLeder =
                    event.brukerSvar
                        ?.riktigNarmesteLeder
                        ?.svar
                        .toJaNei(),
                nyNarmesteLeder =
                    event.sporsmals
                        ?.firstOrNull { it.shortName == ShortNameDTO.NY_NARMESTE_LEDER }
                        ?.svar
                        .toJaNei(),
            ),
        fnr = kafkaMetadata.fnr,
        orgnummer = event.arbeidsgiver?.orgnummer,
        tidligsteFom = sykmelding.sykmeldingsperioder.minOfOrNull { it.fom },
    )

private fun String?.toJaNei(): JaNei? = JaNei.entries.firstOrNull { it.name == this }
