package no.nav.syfo.application.outbox

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import no.nav.syfo.application.outbox.domain.OutboxStatus
import java.time.Duration
import java.time.Instant

class OutboxRetentionTest :
    FunSpec({
        val now = Instant.parse("2026-06-01T12:00:00Z")
        val retentionPeriod = Duration.ofDays(90)

        test("sletter fullførte rader eldre enn grensen i batcher til ingen gjenstår") {
            val repository = FakeOutboxRepository()

            fun completed(completedAt: Instant) =
                repository.add(now.minus(Duration.ofDays(200))).also {
                    val row = repository.row(it)
                    repository.rows[it] =
                        row.copy(status = OutboxStatus.SENT, completedAt = completedAt)
                }
            repeat(5) { completed(now.minus(retentionPeriod).minusSeconds(1)) }
            val atLimit = completed(now.minus(retentionPeriod).plusSeconds(1))
            val pending = repository.add(now.minus(Duration.ofDays(200)))
            val retention =
                OutboxRetention(
                    repository = repository,
                    messageTypes = listOf(TestMessageType.TEST),
                    clock = MutableClock(now),
                    retentionPeriod = retentionPeriod,
                    batchSize = 2,
                )

            retention.runOnce() shouldBe 5

            repository.rows.keys shouldBe setOf(atLimit, pending)
        }
    })
