package no.nav.syfo.application.outbox.domain

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.time.Instant

class NewOutboxMessageTest :
    FunSpec({
        test("genererer tidsordnet UUIDv7 som primærnøkkel") {
            val message =
                NewOutboxMessage(
                    messageType = TestType,
                    dedupKey = "dedup",
                    externalRef = "ref",
                    payload = "{}",
                    availableAt = Instant.EPOCH,
                )

            message.uuid.version() shouldBe 7
        }
    })

private object TestType : OutboxMessageType {
    override val value = "TEST"
}
