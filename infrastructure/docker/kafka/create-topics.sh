#!/bin/sh
set -e

BIN=/opt/kafka/bin/kafka-topics.sh
BOOTSTRAP=kafka:19092

create() {
    $BIN --bootstrap-server $BOOTSTRAP --create --if-not-exists \
        --topic "$1" --partitions "$2" --replication-factor 1 \
        --config retention.ms="$3"
}

# retention per architecture, raw 7d changes 30d incidents 90d dlq 14d
create metrics.events 6 604800000
create logs.events 6 604800000
create traces.events 6 604800000
create change.events 3 2592000000
create incidents.events 3 7776000000

for t in metrics logs traces change incidents; do
    create "traya.dlq.$t.events" 1 1209600000
done

$BIN --bootstrap-server $BOOTSTRAP --list
