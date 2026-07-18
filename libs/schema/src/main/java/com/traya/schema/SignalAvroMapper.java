package com.traya.schema;

import com.traya.schema.avro.SignalKind;
import com.traya.telemetry.Signal;
import com.traya.telemetry.SignalType;
import java.util.HashMap;
import java.util.Map;

public final class SignalAvroMapper {

    private SignalAvroMapper() {}

    public static com.traya.schema.avro.Signal toAvro(Signal s) {
        return com.traya.schema.avro.Signal.newBuilder()
                .setTenantId(s.tenantId())
                .setServiceName(s.serviceName())
                .setServiceVersion(s.serviceVersion())
                .setSignalType(SignalKind.valueOf(s.type().name()))
                .setName(s.name())
                .setTimestampUnixNano(s.timestampUnixNano())
                .setValue(s.value())
                .setBody(s.body())
                .setAttributes(Map.copyOf(s.attributes()))
                .setTraceId(s.traceId())
                .setSpanId(s.spanId())
                .setParentSpanId(s.parentSpanId())
                .setDurationNanos(s.durationNanos())
                .setStatusCode(s.statusCode())
                .setIdempotencyKey(s.idempotencyKey())
                .build();
    }

    public static Signal fromAvro(com.traya.schema.avro.Signal a) {
        Map<String, String> attributes = new HashMap<>();
        a.getAttributes().forEach((k, v) -> attributes.put(k.toString(), v.toString()));
        return Signal.builder()
                .tenantId(a.getTenantId().toString())
                .serviceName(a.getServiceName().toString())
                .serviceVersion(str(a.getServiceVersion()))
                .type(SignalType.valueOf(a.getSignalType().name()))
                .name(a.getName().toString())
                .timestampUnixNano(a.getTimestampUnixNano())
                .value(a.getValue())
                .body(str(a.getBody()))
                .attributes(attributes)
                .traceId(str(a.getTraceId()))
                .spanId(str(a.getSpanId()))
                .parentSpanId(str(a.getParentSpanId()))
                .durationNanos(a.getDurationNanos())
                .statusCode(str(a.getStatusCode()))
                .idempotencyKey(str(a.getIdempotencyKey()))
                .build();
    }

    private static String str(CharSequence v) {
        return v == null ? null : v.toString();
    }
}
