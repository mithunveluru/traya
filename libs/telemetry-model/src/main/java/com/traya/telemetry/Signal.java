package com.traya.telemetry;

import java.util.Map;
import java.util.Objects;

public record Signal(
        String tenantId,
        String serviceName,
        String serviceVersion,
        SignalType type,
        String name,
        long timestampUnixNano,
        Double value,
        MetricMeaning metricMeaning,
        String body,
        Map<String, String> attributes,
        String traceId,
        String spanId,
        String parentSpanId,
        Long durationNanos,
        String statusCode,
        String idempotencyKey) {

    public Signal {
        requireNonBlank(tenantId, "tenantId");
        requireNonBlank(serviceName, "serviceName");
        Objects.requireNonNull(type, "type");
        requireNonBlank(name, "name");
        if (timestampUnixNano <= 0) {
            throw new IllegalArgumentException("timestampUnixNano must be positive");
        }
        attributes = attributes == null ? Map.of() : Map.copyOf(attributes);
        if (type == SignalType.TRACE) {
            requireNonBlank(traceId, "traceId");
            requireNonBlank(spanId, "spanId");
        }
    }

    private static void requireNonBlank(String v, String field) {
        if (v == null || v.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
    }

    public Signal withIdempotencyKey(String key) {
        return new Signal(
                tenantId,
                serviceName,
                serviceVersion,
                type,
                name,
                timestampUnixNano,
                value,
                metricMeaning,
                body,
                attributes,
                traceId,
                spanId,
                parentSpanId,
                durationNanos,
                statusCode,
                key);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private String tenantId;
        private String serviceName;
        private String serviceVersion;
        private SignalType type;
        private String name;
        private long timestampUnixNano;
        private Double value;
        private MetricMeaning metricMeaning;
        private String body;
        private Map<String, String> attributes = Map.of();
        private String traceId;
        private String spanId;
        private String parentSpanId;
        private Long durationNanos;
        private String statusCode;
        private String idempotencyKey;

        public Builder tenantId(String v) {
            this.tenantId = v;
            return this;
        }

        public Builder serviceName(String v) {
            this.serviceName = v;
            return this;
        }

        public Builder serviceVersion(String v) {
            this.serviceVersion = v;
            return this;
        }

        public Builder type(SignalType v) {
            this.type = v;
            return this;
        }

        public Builder name(String v) {
            this.name = v;
            return this;
        }

        public Builder timestampUnixNano(long v) {
            this.timestampUnixNano = v;
            return this;
        }

        public Builder value(Double v) {
            this.value = v;
            return this;
        }

        /** Null for a gauge. */
        public Builder metricMeaning(MetricMeaning v) {
            this.metricMeaning = v;
            return this;
        }

        public Builder body(String v) {
            this.body = v;
            return this;
        }

        public Builder attributes(Map<String, String> v) {
            this.attributes = v;
            return this;
        }

        public Builder traceId(String v) {
            this.traceId = v;
            return this;
        }

        public Builder spanId(String v) {
            this.spanId = v;
            return this;
        }

        public Builder parentSpanId(String v) {
            this.parentSpanId = v;
            return this;
        }

        public Builder durationNanos(Long v) {
            this.durationNanos = v;
            return this;
        }

        public Builder statusCode(String v) {
            this.statusCode = v;
            return this;
        }

        public Builder idempotencyKey(String v) {
            this.idempotencyKey = v;
            return this;
        }

        public Signal build() {
            return new Signal(
                    tenantId,
                    serviceName,
                    serviceVersion,
                    type,
                    name,
                    timestampUnixNano,
                    value,
                    metricMeaning,
                    body,
                    attributes,
                    traceId,
                    spanId,
                    parentSpanId,
                    durationNanos,
                    statusCode,
                    idempotencyKey);
        }
    }
}
