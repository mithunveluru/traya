package com.traya.schema;

import java.util.Map;

public final class SchemaSubjects {

    private SchemaSubjects() {}

    // topic name subject strategy
    public static final Map<String, String> SUBJECT_TO_SCHEMA_FILE = Map.of(
            "metrics.events-value", "signal.avsc",
            "logs.events-value", "signal.avsc",
            "traces.events-value", "signal.avsc",
            "change.events-value", "change_event.avsc",
            "incidents.events-value", "incident_event.avsc");
}
