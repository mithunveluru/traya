package com.traya.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.traya.schema.Topics;
import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import io.confluent.kafka.serializers.KafkaAvroDeserializerConfig;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.exporter.otlp.http.metrics.OtlpHttpMetricExporter;
import io.opentelemetry.exporter.otlp.trace.OtlpGrpcSpanExporter;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.export.PeriodicMetricReader;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.KafkaContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/** End-to-end: OTel SDK export → gateway → correct Kafka topic, key, and Avro payload. */
@Testcontainers
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"traya.gateway.grpc-port=0", "traya.schema-registry.url=mock://it"})
class GatewayKafkaIntegrationTest {

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("confluentinc/cp-kafka:7.8.0"));

    @DynamicPropertySource
    static void kafkaProperties(DynamicPropertyRegistry registry) {
        registry.add("traya.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
    }

    @LocalServerPort
    int httpPort;

    @Autowired
    OtlpGrpcServer grpcServer;

    private KafkaConsumer<String, Object> consumer(String topic) {
        Map<String, Object> config = new HashMap<>();
        config.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        config.put(ConsumerConfig.GROUP_ID_CONFIG, "it-" + topic + "-" + System.nanoTime());
        config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        config.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        config.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, KafkaAvroDeserializer.class);
        config.put(KafkaAvroDeserializerConfig.SCHEMA_REGISTRY_URL_CONFIG, "mock://it");
        config.put(KafkaAvroDeserializerConfig.SPECIFIC_AVRO_READER_CONFIG, true);
        KafkaConsumer<String, Object> consumer = new KafkaConsumer<>(config);
        consumer.subscribe(List.of(topic));
        return consumer;
    }

    private List<ConsumerRecord<String, Object>> pollAtLeast(String topic, int count) {
        List<ConsumerRecord<String, Object>> records = new ArrayList<>();
        try (var consumer = consumer(topic)) {
            Instant deadline = Instant.now().plusSeconds(30);
            while (records.size() < count && Instant.now().isBefore(deadline)) {
                consumer.poll(Duration.ofMillis(500)).forEach(records::add);
            }
        }
        assertThat(records).hasSizeGreaterThanOrEqualTo(count);
        return records;
    }

    @Test
    void otelSdkHttpMetricExportLandsOnMetricsTopicWithSeriesKey() {
        OtlpHttpMetricExporter exporter = OtlpHttpMetricExporter.builder()
                .setEndpoint("http://localhost:" + httpPort + "/v1/metrics")
                .addHeader("Authorization", "Bearer local-dev-token")
                .build();
        SdkMeterProvider meterProvider = SdkMeterProvider.builder()
                .setResource(Resource.builder().put("service.name", "checkout").build())
                .registerMetricReader(PeriodicMetricReader.builder(exporter)
                        .setInterval(Duration.ofDays(1))
                        .build())
                .build();
        Meter meter = meterProvider.get("it");
        meter.counterBuilder("orders.placed").build().add(3);
        assertThat(meterProvider
                        .forceFlush()
                        .join(10, java.util.concurrent.TimeUnit.SECONDS)
                        .isSuccess())
                .isTrue();
        meterProvider.close();

        var records = pollAtLeast(Topics.METRICS, 1);
        var record = records.get(0);
        assertThat(record.key()).isEqualTo("tnt_local:checkout:orders.placed");
        var signal = (com.traya.schema.avro.Signal) record.value();
        assertThat(signal.getTenantId().toString()).isEqualTo("tnt_local");
        assertThat(signal.getServiceName().toString()).isEqualTo("checkout");
        assertThat(signal.getValue()).isEqualTo(3.0);
        assertThat(signal.getIdempotencyKey().toString()).isNotBlank();
    }

    @Test
    void otelSdkGrpcSpanExportLandsOnTracesTopicKeyedByTraceId() {
        OtlpGrpcSpanExporter exporter = OtlpGrpcSpanExporter.builder()
                .setEndpoint("http://localhost:" + grpcServer.port())
                .addHeader("Authorization", "Bearer local-dev-token")
                .build();
        SdkTracerProvider tracerProvider = SdkTracerProvider.builder()
                .setResource(Resource.builder().put("service.name", "payment").build())
                .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                .build();
        Tracer tracer = tracerProvider.get("it");
        var span = tracer.spanBuilder("db.query")
                .setAttribute(AttributeKey.stringKey("db.system"), "postgres")
                .startSpan();
        span.end();
        assertThat(tracerProvider
                        .forceFlush()
                        .join(10, java.util.concurrent.TimeUnit.SECONDS)
                        .isSuccess())
                .isTrue();
        tracerProvider.close();

        String traceId = span.getSpanContext().getTraceId();
        var records = pollAtLeast(Topics.TRACES, 1);
        var record = records.stream()
                .filter(r -> r.key().equals(traceId))
                .findFirst()
                .orElseThrow();
        var signal = (com.traya.schema.avro.Signal) record.value();
        assertThat(signal.getServiceName().toString()).isEqualTo("payment");
        assertThat(signal.getName().toString()).isEqualTo("db.query");
        assertThat(signal.getAttributes().toString()).contains("postgres");
        assertThat(signal.getDurationNanos()).isNotNull();
    }

    @Test
    void doubleDeliveryProducesIdenticalIdempotencyKeysAndPartitions() {
        var webClient = org.springframework.web.reactive.function.client.WebClient.create();
        String body =
                """
                [{"serviceName":"checkout","name":"dup.metric","timestampUnixNano":1737045600000000000,
                  "value":9.0,"attributes":{"route":"/pay"}}]
                """;
        for (int i = 0; i < 2; i++) {
            webClient
                    .post()
                    .uri("http://localhost:" + httpPort + "/telemetry/metrics")
                    .header("Authorization", "Bearer local-dev-token")
                    .header("Content-Type", "application/json")
                    .bodyValue(body)
                    .retrieve()
                    .toBodilessEntity()
                    .block();
        }

        var records = pollAtLeast(Topics.METRICS, 2).stream()
                .filter(r -> r.key().equals("tnt_local:checkout:dup.metric"))
                .toList();
        assertThat(records).hasSizeGreaterThanOrEqualTo(2);
        var first = (com.traya.schema.avro.Signal) records.get(0).value();
        var second = (com.traya.schema.avro.Signal) records.get(1).value();
        assertThat(first.getIdempotencyKey().toString())
                .isEqualTo(second.getIdempotencyKey().toString());
        assertThat(records.get(0).partition()).isEqualTo(records.get(1).partition());
    }

    @Test
    void changeEventLandsOnChangesTopicWithDerivedId() {
        var response = org.springframework.web.reactive.function.client.WebClient.create()
                .post()
                .uri("http://localhost:" + httpPort + "/api/v1/events")
                .header("Authorization", "Bearer local-dev-token")
                .header("Content-Type", "application/json")
                .bodyValue(
                        """
                        {"service":"payment","event_type":"deploy","version":"2.3.1",
                         "occurred_at":"2026-01-16T10:00:00Z","idempotency_key":"deploy:payment:2.3.1"}
                        """)
                .retrieve()
                .toEntity(java.util.Map.class)
                .block();
        assertThat(response.getStatusCode().value()).isEqualTo(202);
        assertThat(response.getBody().get("status")).isEqualTo("accepted");
        assertThat(response.getBody().get("id").toString()).startsWith("evt_");

        var records = pollAtLeast(com.traya.schema.Topics.CHANGES, 1).stream()
                .filter(r -> r.key().equals("tnt_local:payment"))
                .toList();
        assertThat(records).isNotEmpty();
        var event = (com.traya.schema.avro.ChangeEvent) records.get(0).value();
        assertThat(event.getEventType().name()).isEqualTo("DEPLOY");
        assertThat(event.getVersion().toString()).isEqualTo("2.3.1");
        assertThat(event.getIdempotencyKey().toString()).isEqualTo("deploy:payment:2.3.1");
        assertThat(event.getOccurredAtEpochMillis())
                .isEqualTo(java.time.Instant.parse("2026-01-16T10:00:00Z").toEpochMilli());
    }

    @Test
    void remoteWriteAdapterAcceptsSnappyProtobuf() throws Exception {
        var request = com.traya.gateway.promrw.proto.RemoteWriteProto.WriteRequest.newBuilder()
                .addTimeseries(com.traya.gateway.promrw.proto.RemoteWriteProto.TimeSeries.newBuilder()
                        .addLabels(com.traya.gateway.promrw.proto.RemoteWriteProto.Label.newBuilder()
                                .setName("__name__")
                                .setValue("process_cpu_seconds_total"))
                        .addLabels(com.traya.gateway.promrw.proto.RemoteWriteProto.Label.newBuilder()
                                .setName("job")
                                .setValue("legacy-svc"))
                        .addSamples(com.traya.gateway.promrw.proto.RemoteWriteProto.Sample.newBuilder()
                                .setValue(42.0)
                                .setTimestamp(1_737_045_600_000L)))
                .build();
        byte[] compressed = org.xerial.snappy.Snappy.compress(request.toByteArray());

        var status = org.springframework.web.reactive.function.client.WebClient.create()
                .post()
                .uri("http://localhost:" + httpPort + "/api/v1/write")
                .header("Authorization", "Bearer local-dev-token")
                .header("Content-Type", "application/x-protobuf")
                .bodyValue(compressed)
                .retrieve()
                .toBodilessEntity()
                .block()
                .getStatusCode();
        assertThat(status.is2xxSuccessful()).isTrue();

        var records = pollAtLeast(Topics.METRICS, 1).stream()
                .filter(r -> r.key().equals("tnt_local:legacy-svc:process_cpu_seconds_total"))
                .toList();
        assertThat(records).isNotEmpty();
    }
}
