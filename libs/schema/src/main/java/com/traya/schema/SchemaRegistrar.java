package com.traya.schema;

import io.confluent.kafka.schemaregistry.avro.AvroSchema;
import io.confluent.kafka.schemaregistry.client.CachedSchemaRegistryClient;
import io.confluent.kafka.schemaregistry.client.SchemaRegistryClient;
import java.util.Map;

public final class SchemaRegistrar {

    public static void main(String[] args) throws Exception {
        String url = args.length > 0 ? args[0] : "http://localhost:8081";
        register(new CachedSchemaRegistryClient(url, 16));
        System.out.println("all subjects registered at " + url);
    }

    static void register(SchemaRegistryClient client) throws Exception {
        for (Map.Entry<String, String> e : SchemaSubjects.SUBJECT_TO_SCHEMA_FILE.entrySet()) {
            String subject = e.getKey();
            AvroSchema schema = new AvroSchema(SchemaLoader.fromClasspath(e.getValue()));
            if (!client.getAllSubjects().contains(subject) || client.testCompatibility(subject, schema)) {
                int id = client.register(subject, schema);
                client.updateCompatibility(subject, "BACKWARD");
                System.out.println(subject + " -> id " + id);
            } else {
                throw new IllegalStateException("incompatible schema for " + subject);
            }
        }
    }

    private SchemaRegistrar() {}
}
