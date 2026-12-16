package no.nav.syfo.narmesteledervarsel.application

import java.time.Duration

data class NarmestelederVarselSettings(
    val storageEnabled: Boolean,
    val maxAge: Duration,
    val publishingEnabled: Boolean = false,
) {
    init {
        require(storageEnabled || !publishingEnabled) {
            "Narmesteleder varsel publishing requires storage, which also handles cancellation"
        }
        require(!maxAge.isNegative && !maxAge.isZero) {
            "Narmesteleder varsel max age must be positive"
        }
        require(maxAge < COMPLETED_ROW_RETENTION) {
            "Narmesteleder varsel max age must be shorter than the retention of completed rows"
        }
    }

    companion object {
        val COMPLETED_ROW_RETENTION: Duration = Duration.ofDays(90)
    }
}
