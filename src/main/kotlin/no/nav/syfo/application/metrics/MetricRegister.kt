package no.nav.syfo.application.metrics

import io.prometheus.client.Counter
import io.prometheus.client.Histogram

const val METRICS_NS = "dinesykmeldte_backend"

val HENDELSE_CLEANUP_CANDIDATES: Counter =
    Counter
        .build()
        .namespace(METRICS_NS)
        .name("hendelse_cleanup_candidates_total")
        .help("Hendelser requiring an ident lookup during cleanup")
        .register()

val HENDELSE_CLEANUP_DEFERRED: Counter =
    Counter
        .build()
        .namespace(METRICS_NS)
        .name("hendelse_cleanup_deferred_total")
        .labelNames("reason")
        .help("Hendelser retained because the ident lookup was unresolved")
        .register()

val HENDELSE_CLEANUP_UNRESOLVED_RUNS: Counter =
    Counter
        .build()
        .namespace(METRICS_NS)
        .name("hendelse_cleanup_unresolved_runs_total")
        .help("Cleanup runs with at least one unresolved ident lookup")
        .register()

val IDENTER_LOOKUP_COUNTER: Counter =
    Counter
        .build()
        .namespace(METRICS_NS)
        .name("identer_lookup_total")
        .labelNames(
            "outcome",
        ).help("Identifier lookups per requested ident")
        .register()

val IDENTER_FALLBACK_COUNTER: Counter =
    Counter
        .build()
        .namespace(METRICS_NS)
        .name("identer_fallback_total")
        .labelNames("reason")
        .help("Identifier lookups falling back to exact match")
        .register()

val RELATION_SCOPE_DENIED_COUNTER: Counter =
    Counter
        .build()
        .namespace(METRICS_NS)
        .name("relation_scope_denied_total")
        .help("Relations denied widened scope because of multiple active relations")
        .register()

val HTTP_HISTOGRAM: Histogram =
    Histogram
        .Builder()
        .labelNames("path")
        .name("requests_duration_seconds")
        .help("http requests durations for incoming requests in seconds")
        .register()

val DEAKTIVERT_LEDER_COUNTER: Counter =
    Counter
        .build()
        .namespace(METRICS_NS)
        .name("deaktivert_leder_counter")
        .help("Antall NL-koblinger deaktivert av leder")
        .register()

val NL_BRUDD_ESYFO_NARMESTELEDER_COUNTER: Counter =
    Counter
        .build()
        .namespace(METRICS_NS)
        .name("nl_brudd_esyfo_narmesteleder_counter")
        .labelNames("result")
        .help(
            "Antall forsøk på deaktivering av NL-kobling via esyfo-narmesteleder, fordelt på resultat",
        ).register()

val NL_TOPIC_COUNTER: Counter =
    Counter
        .build()
        .labelNames("status")
        .name("nl_topic_counter")
        .namespace(METRICS_NS)
        .help("Counts NL-messages from kafka (new or deleted)")
        .register()

val SYKMELDING_TOPIC_COUNTER: Counter =
    Counter
        .build()
        .name("sykmelding_topic_counter")
        .namespace(METRICS_NS)
        .help("Counts sendte sykmeldinger from kafka (new or deleted)")
        .register()

val SYKMELDING_TOPIC_ACTION_COUNTER: Counter =
    Counter
        .build()
        .labelNames("action")
        .name("sykmelding_topic_action_counter")
        .namespace(METRICS_NS)
        .help(
            "Counts sendte sykmeldinger from kafka, separating by action(upsert, delete, tombstone)",
        ).register()

val SOKNAD_TOPIC_COUNTER: Counter =
    Counter
        .build()
        .name("soknad_topic_counter")
        .namespace(METRICS_NS)
        .help("Counts sendte soknader from kafka")
        .register()

val HENDELSE_TOPIC_COUNTER: Counter =
    Counter
        .build()
        .labelNames("status")
        .name("hendelse_topic_counter")
        .namespace(METRICS_NS)
        .help("Counts hendelser from kafka")
        .register()

val SLETTET_COUNTER: Counter =
    Counter
        .build()
        .labelNames("ressurs")
        .name("slettet_counter")
        .namespace(METRICS_NS)
        .help("Antall slettede ressurser")
        .register()

val KAFKA_CONSUMER_RESTART_COUNTER: Counter =
    Counter
        .build()
        .name("kafka_consumer_restart")
        .namespace(METRICS_NS)
        .help("Number of times kafka consumer has restarted due to error in message processing")
        .register()
