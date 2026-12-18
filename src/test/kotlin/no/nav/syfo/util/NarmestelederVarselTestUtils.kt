package no.nav.syfo.util

import no.nav.syfo.narmesteledervarsel.application.NarmestelederVarselSettings
import no.nav.syfo.narmesteledervarsel.application.ScheduleSykmeldingVarselUseCase
import no.nav.syfo.narmesteledervarsel.application.SykmeldingVarselQueue
import no.nav.syfo.narmesteledervarsel.infrastructure.ExposedActiveNarmestelederLookup
import no.nav.syfo.narmesteledervarsel.infrastructure.ExposedSykefravaerStartLookup
import no.nav.syfo.narmesteledervarsel.infrastructure.ExposedSykmeldingVarselQueue
import no.nav.syfo.narmesteledervarsel.infrastructure.NarmestelederVarselMetrics
import java.time.Clock
import java.time.Duration

fun testScheduleSykmeldingVarselUseCase(
    storageEnabled: Boolean = true,
    clock: Clock = Clock.systemUTC(),
    queue: SykmeldingVarselQueue = ExposedSykmeldingVarselQueue(TestDb.exposedDatabase),
) = ScheduleSykmeldingVarselUseCase(
    queue = queue,
    narmesteledere = ExposedActiveNarmestelederLookup(TestDb.exposedDatabase),
    sykefravaerStart = ExposedSykefravaerStartLookup(TestDb.exposedDatabase),
    metrics = NarmestelederVarselMetrics,
    settings = NarmestelederVarselSettings(storageEnabled, Duration.ofHours(72)),
    clock = clock,
)

fun narmestelederVarselStatuses(): Map<String, String> =
    TestDb.database.connection.use { connection ->
        connection
            .prepareStatement(
                "SELECT dedup_key, status FROM outbox " +
                    "WHERE message_type = 'NARMESTELEDER_SYKMELDING_VARSEL'",
            ).use { ps ->
                ps.executeQuery().use { rs ->
                    buildMap {
                        while (rs.next()) put(rs.getString("dedup_key"), rs.getString("status"))
                    }
                }
            }
    }
