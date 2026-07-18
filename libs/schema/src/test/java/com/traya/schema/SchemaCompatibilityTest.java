package com.traya.schema;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Set;
import org.apache.avro.Schema;
import org.apache.avro.SchemaCompatibility;
import org.apache.avro.SchemaCompatibility.SchemaCompatibilityType;
import org.junit.jupiter.api.Test;

class SchemaCompatibilityTest {

    private static final List<String> SCHEMA_FILES = List.of("signal.avsc", "change_event.avsc", "incident_event.avsc");

    // baseline copies pin the published contract, update them deliberately
    @Test
    void currentSchemasReadDataWrittenWithBaseline() {
        for (String file : SCHEMA_FILES) {
            Schema current = SchemaLoader.fromClasspath(file);
            Schema baseline = SchemaLoader.fromClasspath("baseline/" + file);
            SchemaCompatibility.SchemaPairCompatibility result =
                    SchemaCompatibility.checkReaderWriterCompatibility(current, baseline);
            assertEquals(
                    SchemaCompatibilityType.COMPATIBLE,
                    result.getType(),
                    file + " is not backward compatible: " + result.getDescription());
        }
    }

    @Test
    void everyTopicSubjectHasASchemaFile() {
        assertEquals(
                Set.of(
                        "metrics.events-value",
                        "logs.events-value",
                        "traces.events-value",
                        "change.events-value",
                        "incidents.events-value"),
                SchemaSubjects.SUBJECT_TO_SCHEMA_FILE.keySet());
        SchemaSubjects.SUBJECT_TO_SCHEMA_FILE.values().forEach(SchemaLoader::fromClasspath);
    }
}
