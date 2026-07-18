package com.traya.gateway;

import com.traya.telemetry.IdempotencyKeys;
import com.traya.telemetry.Signal;
import com.traya.telemetry.SignalType;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The single ingest path all receivers funnel into: assign the idempotency
 * key, pass the shed gate, publish. A Kafka failure fails the whole request
 * (503) so the sender retries; idempotency keys make that retry safe.
 */
@Service
public class IngestService {

    public record Summary(int accepted, int shed) {}

    private final SignalKafkaPublisher publisher;
    private final LoadShedGate gate;
    private final Map<SignalType, Counter> acceptedCounters = new EnumMap<>(SignalType.class);

    IngestService(SignalKafkaPublisher publisher, LoadShedGate gate, MeterRegistry registry) {
        this.publisher = publisher;
        this.gate = gate;
        for (SignalType type : SignalType.values()) {
            acceptedCounters.put(
                    type,
                    Counter.builder("traya_gateway_signals_accepted_total")
                            .tag("type", type.name().toLowerCase())
                            .register(registry));
        }
    }

    public Mono<Summary> ingest(List<Signal> signals) {
        return Flux.fromIterable(signals)
                .flatMap(this::ingestOne)
                .reduce(
                        new Summary(0, 0),
                        (s, accepted) -> accepted
                                ? new Summary(s.accepted() + 1, s.shed())
                                : new Summary(s.accepted(), s.shed() + 1));
    }

    private Mono<Boolean> ingestOne(Signal signal) {
        if (!gate.tryAcquire(signal.type())) {
            return Mono.just(false);
        }
        Signal keyed = signal.withIdempotencyKey(IdempotencyKeys.forSignal(signal));
        return publisher.publish(keyed).doFinally(s -> gate.release()).then(Mono.fromCallable(() -> {
            acceptedCounters.get(signal.type()).increment();
            return true;
        }));
    }
}
