package com.traya.gateway;

import com.traya.gateway.promrw.proto.RemoteWriteProto.WriteRequest;
import com.traya.telemetry.Signal;
import com.traya.telemetry.SignalType;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import org.xerial.snappy.Snappy;
import reactor.core.publisher.Mono;

/** Prometheus remote-write v1 legacy adapter: snappy-framed protobuf on /api/v1/write. */
@RestController
class PromRemoteWriteController {

    private final IngestService ingest;

    PromRemoteWriteController(IngestService ingest) {
        this.ingest = ingest;
    }

    @PostMapping("/api/v1/write")
    Mono<ResponseEntity<Void>> write(@RequestBody byte[] body, ServerWebExchange exchange) throws IOException {
        WriteRequest request = WriteRequest.parseFrom(Snappy.uncompress(body));
        List<Signal> signals = toSignals(request, TenantAuthWebFilter.tenant(exchange));
        return ingest.ingest(signals).map(summary -> {
            if (!signals.isEmpty() && summary.accepted() == 0 && summary.shed() > 0) {
                return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).build();
            }
            return ResponseEntity.noContent().build();
        });
    }

    static List<Signal> toSignals(WriteRequest request, String tenantId) {
        List<Signal> signals = new ArrayList<>();
        for (var series : request.getTimeseriesList()) {
            String name = null;
            String job = null;
            Map<String, String> attributes = new HashMap<>();
            for (var label : series.getLabelsList()) {
                switch (label.getName()) {
                    case "__name__" -> name = label.getValue();
                    case "job" -> job = label.getValue();
                    default -> attributes.put(label.getName(), label.getValue());
                }
            }
            if (name == null || name.isBlank() || job == null || job.isBlank()) {
                throw new IllegalArgumentException("remote-write series requires __name__ and job labels");
            }
            for (var sample : series.getSamplesList()) {
                // NaN samples are prometheus staleness markers, not data
                if (Double.isNaN(sample.getValue())) {
                    continue;
                }
                signals.add(Signal.builder()
                        .tenantId(tenantId)
                        .serviceName(job)
                        .type(SignalType.METRIC)
                        .name(name)
                        .timestampUnixNano(sample.getTimestamp() * 1_000_000L)
                        .value(sample.getValue())
                        .attributes(attributes)
                        .build());
            }
        }
        return signals;
    }
}
