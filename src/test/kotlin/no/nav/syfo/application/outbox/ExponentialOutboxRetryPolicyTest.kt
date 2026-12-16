package no.nav.syfo.application.outbox

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.time.Duration
import java.time.Instant

class ExponentialOutboxRetryPolicyTest :
    FunSpec({
        val failedAt = Instant.parse("2026-01-01T12:00:00Z")

        context("ventetiden dobles fra 1 minutt og stopper på 1 time") {
            val policy = ExponentialOutboxRetryPolicy(randomDouble = { 0.0 })
            val cases = listOf(0 to 1L, 1 to 2L, 5 to 32L, 6 to 60L, 1_000 to 60L)
            cases.forEach { (previousFailures, minutes) ->
                test("$previousFailures tidligere feil gir $minutes minutter") {
                    policy.nextRetryAt(previousFailures, failedAt) shouldBe
                        failedAt.plus(Duration.ofMinutes(minutes))
                }
            }
        }

        test("jitter korter ventetiden med inntil 20 prosent") {
            val policy = ExponentialOutboxRetryPolicy(randomDouble = { 1.0 })

            policy.nextRetryAt(0, failedAt) shouldBe failedAt.plusSeconds(48)
        }
    })
