#!/bin/sh
set -e

ch() {
    clickhouse-client --host clickhouse --user "$CLICKHOUSE_USER" --password "$CLICKHOUSE_PASSWORD" "$@"
}

ch -q "CREATE TABLE IF NOT EXISTS $CLICKHOUSE_DB.schema_migrations
       (name String, applied_at DateTime DEFAULT now())
       ENGINE = MergeTree ORDER BY name"

# tracks applied files by name only
for f in /migrations/*.sql; do
    n=$(basename "$f")
    if [ "$(ch -q "SELECT count() FROM $CLICKHOUSE_DB.schema_migrations WHERE name = '$n'")" = "0" ]; then
        ch --database "$CLICKHOUSE_DB" --multiquery <"$f"
        ch -q "INSERT INTO $CLICKHOUSE_DB.schema_migrations (name) VALUES ('$n')"
        echo "applied $n"
    else
        echo "skipped $n"
    fi
done
