package com.traya.telemetry;

public final class PartitionKeys {

    private PartitionKeys() {}

    // keys settled in architecture, changing them reshuffles partitions
    public static String forSignal(Signal s) {
        return switch (s.type()) {
            case METRIC -> s.tenantId() + ":" + s.serviceName() + ":" + s.name();
            case LOG -> s.tenantId() + ":" + s.serviceName();
            case TRACE -> s.traceId();
        };
    }

    public static String forChangeEvent(String tenantId, String serviceName) {
        return tenantId + ":" + serviceName;
    }
}
