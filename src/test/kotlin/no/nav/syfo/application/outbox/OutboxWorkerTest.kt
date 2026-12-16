package no.nav.syfo.application.outbox

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import no.nav.syfo.application.outbox.domain.OutboxStatus
import java.time.Duration
import java.time.Instant

class OutboxWorkerTest :
    FunSpec({
        val start = Instant.parse("2026-01-01T12:00:00Z")
        lateinit var clock: MutableClock
        lateinit var repository: FakeOutboxRepository

        fun worker(
            handler: OutboxMessageHandler,
            config: OutboxWorkerConfig = OutboxWorkerConfig(),
        ) = OutboxWorker(repository, listOf(handler), clock, config)

        beforeEach {
            clock = MutableClock(start)
            repository = FakeOutboxRepository()
        }

        test("sender en klar melding og markerer den SENT") {
            val uuid = repository.add(availableAt = start)
            val handler = ScriptedHandler()

            worker(handler).runOnce()

            handler.attempts.map { it.message.uuid } shouldBe listOf(uuid)
            repository.row(uuid).status shouldBe OutboxStatus.SENT
            repository.row(uuid).completedAt shouldBe start
        }

        test("teknisk feil legger raden tilbake som READY med økende ventetid og samme uuid") {
            val uuid = repository.add(availableAt = start)
            val handler = ScriptedHandler { error("broker utilgjengelig") }
            val worker = worker(handler)

            worker.runOnce()
            repository.row(uuid).status shouldBe OutboxStatus.READY
            repository.row(uuid).failureCount shouldBe 1
            repository.row(uuid).availableAt shouldBe start.plusSeconds(60)

            clock.advance(Duration.ofSeconds(60))
            worker.runOnce()
            repository.row(uuid).failureCount shouldBe 2
            repository.row(uuid).availableAt shouldBe start.plusSeconds(60 + 120)

            handler.attempts.map { it.message.uuid } shouldBe listOf(uuid, uuid)
        }

        test("batchen begrenses av tidsbudsjettet, og et forsøk uten plass startes ikke") {
            val uuids = (0L until 5L).map { repository.add(availableAt = start.plusMillis(it)) }
            clock.advance(Duration.ofSeconds(1))
            // Budget 80 s (100 s lease * 0.8) and 30 s per attempt: at most 2 rows are claimed.
            val handler =
                ScriptedHandler(attemptTimeout = Duration.ofSeconds(30)) {
                    clock.advance(Duration.ofSeconds(60))
                    OutboxResult.Sent
                }
            val config = OutboxWorkerConfig(leaseDuration = Duration.ofSeconds(100))

            worker(handler, config).runOnce()

            handler.attempts.size shouldBe 1
            uuids.map { repository.row(it).status } shouldBe
                listOf(
                    OutboxStatus.SENT,
                    OutboxStatus.CLAIMED,
                    OutboxStatus.READY,
                    OutboxStatus.READY,
                    OutboxStatus.READY,
                )
        }

        test("et tregt forsøk som blir reclaimet kan ikke overskrive det nye claimet") {
            val uuid = repository.add(availableAt = start)
            val config = OutboxWorkerConfig(leaseDuration = Duration.ofMinutes(2))
            lateinit var otherPod: OutboxWorker
            var claimHeldAfterReclaim: Boolean? = null
            var calls = 0
            val handler =
                ScriptedHandler { attempt ->
                    calls++
                    if (calls == 1) {
                        clock.advance(Duration.ofMinutes(3))
                        otherPod.runOnce()
                        claimHeldAfterReclaim = attempt.isClaimHeld()
                        OutboxResult.Cancelled("STALE_RESULT")
                    } else {
                        OutboxResult.Sent
                    }
                }
            otherPod = worker(handler, config)

            worker(handler, config).runOnce()

            claimHeldAfterReclaim shouldBe false
            repository.row(uuid).status shouldBe OutboxStatus.SENT
            repository.row(uuid).cancellationReason shouldBe null
            handler.attempts.map { it.message.uuid } shouldBe listOf(uuid, uuid)
        }
    })
