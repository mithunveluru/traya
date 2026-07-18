package com.traya.schema;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.traya.telemetry.IdempotencyKeys;
import com.traya.telemetry.Signal;
import com.traya.telemetry.SignalType;
import java.io.ByteArrayOutputStream;
import java.util.Map;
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
