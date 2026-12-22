package no.nav.syfo.plugins

import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopping
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import no.nav.syfo.application.outbox.runOutboxTaskPeriodically
import no.nav.syfo.common.delete.DeleteDataService
import no.nav.syfo.common.kafka.CommonKafkaService
import no.nav.syfo.narmesteledervarsel.NarmestelederVarselTasks

fun Application.configureRunningTasks(
    commonKafkaService: CommonKafkaService,
    deleteDataService: DeleteDataService,
    narmestelederVarselTasks: NarmestelederVarselTasks,
) {
    val commonKafkaServiceJob = launch(Dispatchers.IO) { commonKafkaService.startConsumer() }
    val deleteServiceJob = launch(Dispatchers.IO) { deleteDataService.start() }
    val narmestelederVarselJobs =
        narmestelederVarselTasks.tasks.map { task ->
            launch(Dispatchers.IO) {
                runOutboxTaskPeriodically(task.name, task.interval, task.run)
            }
        }
    monitor.subscribe(ApplicationStopping) {
        commonKafkaService.kafkaWakeup()
        commonKafkaServiceJob.cancel()
        deleteServiceJob.cancel()
        narmestelederVarselJobs.forEach { it.cancel() }
    }
}
