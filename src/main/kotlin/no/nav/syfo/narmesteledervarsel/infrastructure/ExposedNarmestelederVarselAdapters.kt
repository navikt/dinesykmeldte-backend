package no.nav.syfo.narmesteledervarsel.infrastructure

import com.fasterxml.jackson.module.kotlin.readValue
import no.nav.syfo.application.database.transaction
import no.nav.syfo.application.outbox.db.cancelPendingOutboxMessages
import no.nav.syfo.application.outbox.db.enqueueOutboxMessage
import no.nav.syfo.application.outbox.domain.NewOutboxMessage
import no.nav.syfo.application.outbox.domain.OutboxMessageType
import no.nav.syfo.narmesteledervarsel.application.ActiveNarmestelederLookup
import no.nav.syfo.narmesteledervarsel.application.NewSykmeldingVarsel
import no.nav.syfo.narmesteledervarsel.application.SendtSykmelding
import no.nav.syfo.narmesteledervarsel.application.SendtSykmeldingLookup
import no.nav.syfo.narmesteledervarsel.application.SykefravaerStartLookup
import no.nav.syfo.narmesteledervarsel.application.SykmeldingVarselQueue
import no.nav.syfo.narmesteledervarsel.domain.CancellationReason
import no.nav.syfo.util.objectMapper
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.javatime.date
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.time.Instant
import java.time.LocalDate

internal enum class NarmestelederVarselMessageType(
    override val value: String,
) : OutboxMessageType {
    SYKMELDING_VARSEL("NARMESTELEDER_SYKMELDING_VARSEL"),
}

internal data class SykmeldingVarselPayload(
    val eventTimestamp: Instant,
) {
    fun toJson(): String = objectMapper.writeValueAsString(this)

    companion object {
        fun fromJson(json: String): SykmeldingVarselPayload = objectMapper.readValue(json)
    }
}

class ExposedSykmeldingVarselQueue(
    private val database: Database,
) : SykmeldingVarselQueue {
    override suspend fun schedule(varsel: NewSykmeldingVarsel): Boolean =
        database.transaction {
            enqueueOutboxMessage(
                NewOutboxMessage(
                    messageType = NarmestelederVarselMessageType.SYKMELDING_VARSEL,
                    dedupKey = varsel.sykmeldingId,
                    externalRef = varsel.sykmeldingId,
                    payload = SykmeldingVarselPayload(varsel.eventTimestamp).toJson(),
                    availableAt = varsel.availableAt,
                ),
            )
        }

    override suspend fun cancelPending(
        sykmeldingId: String,
        reason: CancellationReason,
        now: Instant,
    ): Boolean =
        database.transaction {
            cancelPendingOutboxMessages(
                messageType = NarmestelederVarselMessageType.SYKMELDING_VARSEL,
                externalRef = sykmeldingId,
                reason = reason.name,
                completedAt = now,
            ) > 0
        }
}

private object NarmestelederReadTable : Table("narmesteleder") {
    val pasientFnr = varchar("pasient_fnr", 255)
    val orgnummer = varchar("orgnummer", 255)
}

private object SykmeldingReadTable : Table("sykmelding") {
    val sykmeldingId = varchar("sykmelding_id", 255)
    val pasientFnr = varchar("pasient_fnr", 255)
    val orgnummer = varchar("orgnummer", 255)
}

private object SykmeldtReadTable : Table("sykmeldt") {
    val pasientFnr = varchar("pasient_fnr", 255)
    val startdatoSykefravaer = date("startdato_sykefravaer")
}

class ExposedActiveNarmestelederLookup(
    private val database: Database,
) : ActiveNarmestelederLookup {
    override suspend fun hasActiveNarmesteleder(
        fnr: String,
        orgnummer: String,
    ): Boolean =
        database.transaction {
            !NarmestelederReadTable
                .selectAll()
                .where {
                    (NarmestelederReadTable.pasientFnr eq fnr) and
                        (NarmestelederReadTable.orgnummer eq orgnummer)
                }.limit(1)
                .empty()
        }
}

class ExposedSykefravaerStartLookup(
    private val database: Database,
) : SykefravaerStartLookup {
    override suspend fun startdatoSykefravaer(fnr: String): LocalDate? =
        database.transaction {
            SykmeldtReadTable
                .select(SykmeldtReadTable.startdatoSykefravaer)
                .where { SykmeldtReadTable.pasientFnr eq fnr }
                .singleOrNull()
                ?.get(SykmeldtReadTable.startdatoSykefravaer)
        }
}

class ExposedSendtSykmeldingLookup(
    private val database: Database,
) : SendtSykmeldingLookup {
    override suspend fun find(sykmeldingId: String): SendtSykmelding? =
        database.transaction {
            SykmeldingReadTable
                .select(SykmeldingReadTable.pasientFnr, SykmeldingReadTable.orgnummer)
                .where { SykmeldingReadTable.sykmeldingId eq sykmeldingId }
                .singleOrNull()
                ?.let {
                    SendtSykmelding(
                        it[SykmeldingReadTable.pasientFnr],
                        it[SykmeldingReadTable.orgnummer],
                    )
                }
        }
}
