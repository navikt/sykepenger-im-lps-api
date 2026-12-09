package no.nav.helsearbeidsgiver.kafka

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import no.nav.helsearbeidsgiver.utils.log.logger
import no.nav.helsearbeidsgiver.utils.log.sikkerLogger
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.consumer.OffsetAndMetadata
import org.apache.kafka.common.TopicPartition
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

suspend fun startKafkaConsumer(
    topic: String,
    consumer: KafkaConsumer<String, String>,
    meldingTolker: MeldingTolker,
    enabled: () -> Boolean = { true },
    isLeader: () -> Boolean = { false },
) {
    val logger = LoggerFactory.getLogger(KafkaConsumer::class.java)
    KafkaMonitor.registrerConsumer(topic) // registrer uavhengig av om vi faktisk konsumerer
    if (isLeader()) {
        logger.info("Pod er leder - konsumerer ikke $topic")
        return
    }
    try {
        consumer.subscribe(listOf(topic))
        consumer.asFlow({ consumer.toggleConsumer(enabled, topic) }).collect { record ->
            try {
                if (isLeader()) {
                    logger.warn("Pod er valgt til ny leder! Slutter å konsumere $topic")
                    consumer.close()
                    return@collect
                }
                if (!enabled()) {
                    logger.info("Innvendig enabled-sjekk slår til!") // TODO: Skal bare se om denne faktisk logges
                    consumer.close()
                    return@collect
                }
                val partition = record.partition()
                val topicPartition = TopicPartition(record.topic(), partition)
                val nyttOffset = OffsetAndMetadata(record.offset() + 1)
                // Obs: record.value() kan være null fordi det er implementert i Java
                when (val value: String? = record.value()) {
                    null -> {
                        logger.warn(
                            "Mottok melding med null som value, ignorerer melding med offset: ${record.offset()}, key: ${record.key()}",
                        )
                    }

                    else -> {
                        if (record.timestamp().erInnenforSiste2Aar()) {
                            meldingTolker.lesMelding(value)
                        } else {
                            logger.warn(
                                "Mottok melding som er eldre enn 2 år, ignorerer melding på topic $topic med offset: ${record.offset()} " +
                                    "og timestamp: ${Instant.ofEpochMilli(record.timestamp())}",
                            )
                        }
                    }
                }
                consumer.commitSync(mapOf(topicPartition to nyttOffset))
            } catch (e: Exception) {
                "Feil ved polling / lagring, avslutter! Pod må restartes! Topic = $topic, KafkaPartition = ${record.partition()} og Offset = ${record.offset()}"
                    .let {
                        logger.error(it)
                        sikkerLogger().error(it, e)
                    }
                KafkaMonitor.registrerFeil(topic)
                throw e
            }
        }
    } finally {
        logger.info("Konsumering av $topic er stoppet - lukker consumer")
        consumer.close()
    }
}

fun <K, V> KafkaConsumer<K, V>.toggleConsumer(
    enabled: () -> Boolean,
    topic: String,
) {
    val assignment = this.assignment()
    if (assignment.isEmpty()) {
        // ingen partisjoner er tildelt enda - gjør ingenting
        return
    }
    val konsumeringPauset = this.paused().isNotEmpty()
    if (!enabled() && !konsumeringPauset) {
        logger().warn("Pauser konsumering av topic $topic}")
        this.pause(assignment)
    } else if (enabled() && konsumeringPauset) {
        logger().warn("Gjenopptar konsumering av topic $topic}")
        this.resume(assignment)
    }
}

fun <K, V> KafkaConsumer<K, V>.asFlow(
    toggleSjekk: () -> Unit,
    timeout: Duration = Duration.ofMillis(100),
): Flow<ConsumerRecord<K, V>> =
    flow {
        while (currentCoroutineContext().isActive) {
            toggleSjekk()
            poll(timeout).forEach { emit(it) }
        }
    }

fun Long.erInnenforSiste2Aar(): Boolean = this > Instant.now().minus(365 * 2, ChronoUnit.DAYS).toEpochMilli()

interface MeldingTolker {
    fun lesMelding(melding: String)
}
