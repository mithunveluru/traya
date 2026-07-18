package com.traya.schema;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import org.apache.avro.Schema;

public final class SchemaLoader {

    private SchemaLoader() {}

    public static Schema fromClasspath(String file) {
        try (InputStream in = SchemaLoader.class.getClassLoader().getResourceAsStream(file)) {
            if (in == null) {
                throw new IllegalArgumentException("schema file not on classpath: " + file);
            }
            return new Schema.Parser().parse(in);
        } catch (IOException e) {
            throw new UncheckedIOException("failed to read schema " + file, e);
        }
    }
}
