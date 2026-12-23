package com.traya.schema;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.traya.telemetry.IdempotencyKeys;
import com.traya.telemetry.MetricMeaning;
import com.traya.telemetry.Signal;
import com.traya.telemetry.SignalType;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Map;
import org.apache.avro.Schema;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericDatumWriter;
import org.apache.avro.generic.GenericRecord;
import org.apache.avro.generic.GenericRecordBuilder;
import org.apache.avro.io.BinaryDecoder;
import org.apache.avro.io.BinaryEncoder;
import org.apache.avro.io.DecoderFactory;
import org.apache.avro.io.EncoderFactory;
import org.apache.avro.specific.SpecificDatumReader;
import org.apache.avro.specific.SpecificDatumWriter;
import org.junit.jupiter.api.Test;

class SignalAvroMapperTest {

    @Test
    void keySurvivesAvroRoundTrip() throws Exception {
        Signal original = Signal.builder()
                .tenantId("acme")
                .serviceName("checkout")
                .serviceVersion("1.42.0")
                .type(SignalType.METRIC)
                .name("http.server.duration")
                .timestampUnixNano(1737045600000000000L)
                .value(512.0)
                .attributes(Map.of("http.route", "/pay", "status", "500"))
                .build();
        original = original.withIdempotencyKey(IdempotencyKeys.forSignal(original));

        com.traya.schema.avro.Signal avro = SignalAvroMapper.toAvro(original);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        BinaryEncoder encoder = EncoderFactory.get().binaryEncoder(out, null);
        new SpecificDatumWriter<>(com.traya.schema.avro.Signal.class).write(avro, encoder);
        encoder.flush();

        BinaryDecoder decoder = DecoderFactory.get().binaryDecoder(out.toByteArray(), null);
        com.traya.schema.avro.Signal decodedAvro =
                new SpecificDatumReader<>(com.traya.schema.avro.Signal.class).read(null, decoder);
        Signal decoded = SignalAvroMapper.fromAvro(decodedAvro);

        assertEquals(original, decoded);
        assertEquals(original.idempotencyKey(), IdempotencyKeys.forSignal(decoded));
    }

    @Test
    void whatAMetricMeansSurvivesTheRoundTrip() {
        Signal counter = metric(new MetricMeaning(MetricMeaning.Temporality.CUMULATIVE, true, 41L, null));
        Signal histogram = metric(new MetricMeaning(
                MetricMeaning.Temporality.DELTA,
                true,
                null,
                new MetricMeaning.Histogram(12.5, List.of(0.1, 0.5), List.of(3L, 0L, 1L))));

        assertEquals(counter, SignalAvroMapper.fromAvro(SignalAvroMapper.toAvro(counter)));
        assertEquals(histogram, SignalAvroMapper.fromAvro(SignalAvroMapper.toAvro(histogram)));
    }

    @Test
    void aMetricWrittenBeforeItsMeaningWasCarriedIsALevel() throws Exception {
        Schema old = SchemaLoader.fromClasspath("baseline/signal.avsc");
        GenericRecord record = new GenericRecordBuilder(old)
                .set("tenant_id", "acme")
                .set("service_name", "checkout")
                .set(
                        "signal_type",
                        new GenericData.EnumSymbol(old.getField("signal_type").schema(), "METRIC"))
                .set("name", "http.server.duration.count")
                .set("timestamp_unix_nano", 42L)
                .set("value", 7.0)
                .set("idempotency_key", "k")
                .build();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        BinaryEncoder encoder = EncoderFactory.get().binaryEncoder(out, null);
        new GenericDatumWriter<GenericRecord>(old).write(record, encoder);
        encoder.flush();

        var reader = new SpecificDatumReader<com.traya.schema.avro.Signal>(
                old, com.traya.schema.avro.Signal.getClassSchema());
        Signal decoded = SignalAvroMapper.fromAvro(
                reader.read(null, DecoderFactory.get().binaryDecoder(out.toByteArray(), null)));

        assertEquals(7.0, decoded.value());
        assertNull(decoded.metricMeaning());
    }

    private static Signal metric(MetricMeaning meaning) {
        return Signal.builder()
                .tenantId("acme")
                .serviceName("checkout")
                .type(SignalType.METRIC)
                .name("m")
                .timestampUnixNano(42L)
                .value(4.0)
                .metricMeaning(meaning)
                .idempotencyKey("k")
                .build();
    }

    @Test
    void spanFieldsRoundTrip() {
        Signal span = Signal.builder()
                .tenantId("acme")
                .serviceName("checkout")
                .type(SignalType.TRACE)
                .name("payment.charge")
                .timestampUnixNano(42L)
                .traceId("4bf92f")
                .spanId("a1b2")
                .parentSpanId("root")
                .durationNanos(1_000_000L)
                .statusCode("ERROR")
                .build();
        span = span.withIdempotencyKey(IdempotencyKeys.forSignal(span));
        assertEquals(span, SignalAvroMapper.fromAvro(SignalAvroMapper.toAvro(span)));
    }
}
