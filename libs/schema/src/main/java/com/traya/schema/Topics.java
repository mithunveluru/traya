package com.traya.schema;

import com.traya.telemetry.SignalType;

public final class Topics {

    private Topics() {}

    public static final String METRICS = "metrics.events";
    public static final String LOGS = "logs.events";
    public static final String TRACES = "traces.events";
    public static final String CHANGES = "change.events";
    public static final String INCIDENTS = "incidents.events";

    public static String forSignal(SignalType type) {
        return switch (type) {
            case METRIC -> METRICS;
            case LOG -> LOGS;
            case TRACE -> TRACES;
        };
    }
}
