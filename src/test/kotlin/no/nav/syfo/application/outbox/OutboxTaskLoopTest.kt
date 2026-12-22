package no.nav.syfo.application.outbox

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class OutboxTaskLoopTest :
    FunSpec({
        test("en feilende kjøring stopper ikke løkken") {
            var runs = 0
            val secondRun = CompletableDeferred<Unit>()

            val job =
                launch {
                    runOutboxTaskPeriodically("test", 1.milliseconds) {
                        runs++
                        if (runs == 1) error("feil")
                        secondRun.complete(Unit)
                    }
                }
            withTimeout(5.seconds) { secondRun.await() }
            job.cancel()

            runs shouldBe 2
        }
    })
