package no.nav.syfo.narmesteledervarsel

import no.nav.syfo.Environment
import no.nav.syfo.application.database.Database
import no.nav.syfo.application.database.connectExposed
import no.nav.syfo.application.outbox.db.ExposedOutboxRepository
import no.nav.syfo.narmesteledervarsel.application.NarmestelederVarselSettings
import no.nav.syfo.narmesteledervarsel.application.ScheduleSykmeldingVarselUseCase
import no.nav.syfo.narmesteledervarsel.application.SykmeldingVarselPublisher
import no.nav.syfo.narmesteledervarsel.infrastructure.ExposedActiveNarmestelederLookup
import no.nav.syfo.narmesteledervarsel.infrastructure.ExposedSendtSykmeldingLookup
import no.nav.syfo.narmesteledervarsel.infrastructure.ExposedSykefravaerStartLookup
import no.nav.syfo.narmesteledervarsel.infrastructure.ExposedSykmeldingVarselQueue
import no.nav.syfo.narmesteledervarsel.infrastructure.NarmestelederVarselMetrics
import org.koin.dsl.module
import java.time.Clock
import org.jetbrains.exposed.v1.jdbc.Database as ExposedDatabase

fun narmestelederVarselModule() =
    module {
        single<ExposedDatabase> { connectExposed(get<Database>()) }
        single {
            val env = get<Environment>()
            NarmestelederVarselSettings(
                storageEnabled = env.narmestelederVarselStorageEnabled,
                maxAge = env.narmestelederVarselMaxAge,
                publishingEnabled = env.narmestelederVarselPublishingEnabled,
            )
        }
        single {
            narmestelederVarselTasks(
                settings = get(),
                outbox = ExposedOutboxRepository(get()),
                sykmeldinger = ExposedSendtSykmeldingLookup(get()),
                narmesteledere = ExposedActiveNarmestelederLookup(get()),
                publisher = getOrNull<SykmeldingVarselPublisher>(),
                clock = Clock.systemUTC(),
            )
        }
        single {
            ScheduleSykmeldingVarselUseCase(
                queue = ExposedSykmeldingVarselQueue(get()),
                narmesteledere = ExposedActiveNarmestelederLookup(get()),
                sykefravaerStart = ExposedSykefravaerStartLookup(get()),
                metrics = NarmestelederVarselMetrics,
                settings = get(),
                clock = Clock.systemUTC(),
            )
        }
    }
