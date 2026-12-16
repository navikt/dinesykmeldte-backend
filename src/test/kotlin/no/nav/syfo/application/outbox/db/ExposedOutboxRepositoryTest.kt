package no.nav.syfo.application.outbox.db

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import no.nav.syfo.application.database.transaction
import no.nav.syfo.application.outbox.TestMessageType
import no.nav.syfo.application.outbox.domain.NewOutboxMessage
import no.nav.syfo.util.TestDb
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

class ExposedOutboxRepositoryTest :
    FunSpec({
        val database = TestDb.exposedDatabase
        val repository = ExposedOutboxRepository(database)
        val now = Instant.now().truncatedTo(ChronoUnit.MICROS)
        val lease = Duration.ofMinutes(2)

        suspend fun enqueue(
            ref: String,
            availableAt: Instant = now,
        ): UUID {
            val message =
                NewOutboxMessage(TestMessageType.TEST, ref, ref, """{"a":1}""", availableAt)
            database.transaction { enqueueOutboxMessage(message) }
            return message.uuid
        }

        fun status(uuid: UUID): String =
            TestDb.database.connection.use { connection ->
                connection.prepareStatement("SELECT status FROM outbox WHERE uuid = ?").use {
                    it.setObject(1, uuid)
                    it.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else "DELETED" }
                }
            }

        beforeEach { TestDb.clearAllData() }

        test("claimer bare forfalte rader og hopper over rader som er låst av en annen pod") {
            val locked = enqueue("a")
            val free = enqueue("b")
            enqueue("c", availableAt = now.plusSeconds(60))

            TestDb.database.connection.use { other ->
                other.prepareStatement("SELECT 1 FROM outbox WHERE uuid = ? FOR UPDATE").use {
                    it.setObject(1, locked)
                    it.executeQuery().close()
                }

                repository.claim(TestMessageType.TEST, now, 10, lease).map { it.uuid } shouldBe
                    listOf(free)
                other.rollback()
            }
        }

        test("et utløpt claim kan claimes på nytt, og det gamle tokenet avvises") {
            val uuid = enqueue("a")
            val first = repository.claim(TestMessageType.TEST, now, 10, lease).single()

            repository.claim(TestMessageType.TEST, now, 10, lease) shouldBe emptyList()
            val second =
                repository.claim(TestMessageType.TEST, now.plus(lease), 10, lease).single()

            repository.markSent(uuid, first.claimToken, now) shouldBe false
            repository.markSent(uuid, second.claimToken, now) shouldBe true
            status(uuid) shouldBe "SENT"
        }

        test("claimet holdes bare så lenge leasen dekker fristen") {
            val uuid = enqueue("a")
            val claimed = repository.claim(TestMessageType.TEST, now, 10, lease).single()

            repository.isClaimHeld(uuid, claimed.claimToken, claimed.leaseUntil) shouldBe true
            val tooLate = claimed.leaseUntil.plusMillis(1)
            repository.isClaimHeld(uuid, claimed.claimToken, tooLate) shouldBe false
            repository.isClaimHeld(uuid, UUID.randomUUID(), now) shouldBe false
        }

        test("kansellering av ventende rader tar fra workeren claimet") {
            val uuid = enqueue("a")
            val claimed = repository.claim(TestMessageType.TEST, now, 10, lease).single()

            database.transaction {
                cancelPendingOutboxMessages(TestMessageType.TEST, "a", "WRONG_LEADER", now)
            }

            repository.isClaimHeld(uuid, claimed.claimToken, now) shouldBe false
            repository.markSent(uuid, claimed.claimToken, now) shouldBe false
            status(uuid) shouldBe "CANCELLED"
        }

        test("feil teller opp og gjør raden klar igjen ved neste forsøk") {
            val uuid = enqueue("a")
            val claimed = repository.claim(TestMessageType.TEST, now, 10, lease).single()

            val retryAt = now.plusSeconds(60)
            repository.recordFailure(uuid, claimed.claimToken, now, retryAt) shouldBe true

            repository.claim(TestMessageType.TEST, now, 10, lease) shouldBe emptyList()
            val snapshot = repository.queueSnapshot(TestMessageType.TEST, now.plusSeconds(60))
            snapshot.dueReadyCount shouldBe 1
            snapshot.oldestDueAt shouldBe now.plusSeconds(60)
            snapshot.retryingCount shouldBe 1
            repository
                .claim(TestMessageType.TEST, now.plusSeconds(60), 10, lease)
                .single()
                .failureCount shouldBe 1
        }

        test("retention sletter bare fullførte rader som er eldre enn grensen") {
            val oldSent = enqueue("a")
            val oldCancelled = enqueue("b")
            val recentSent = enqueue("c")
            val pending = enqueue("d", availableAt = now.minus(Duration.ofDays(200)))
            val claims =
                repository.claim(TestMessageType.TEST, now, 4, lease).associateBy { it.uuid }
            val old = now.minus(Duration.ofDays(100))
            repository.markSent(oldSent, claims.getValue(oldSent).claimToken, old)
            val cancelToken = claims.getValue(oldCancelled).claimToken
            repository.markCancelled(oldCancelled, cancelToken, "X", old)
            repository.markSent(recentSent, claims.getValue(recentSent).claimToken, now)
            val cutoff = now.minus(Duration.ofDays(90))

            repository.deleteCompleted(TestMessageType.TEST, cutoff, 1) shouldBe 1
            repository.deleteCompleted(TestMessageType.TEST, cutoff, 10) shouldBe 1
            repository.deleteCompleted(TestMessageType.TEST, cutoff, 10) shouldBe 0

            listOf(oldSent, oldCancelled, recentSent, pending).map(::status) shouldBe
                listOf("DELETED", "DELETED", "SENT", "CLAIMED")
        }
    })
