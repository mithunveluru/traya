from collections import Counter

import numpy as np
import pytest
from opentelemetry.proto.collector.logs.v1.logs_service_pb2 import ExportLogsServiceRequest
from opentelemetry.proto.collector.metrics.v1.metrics_service_pb2 import ExportMetricsServiceRequest
from opentelemetry.proto.collector.trace.v1.trace_service_pb2 import ExportTraceServiceRequest
from opentelemetry.proto.trace.v1.trace_pb2 import Status

import split
from conftest import START
from convert import MAX_RECORD_BYTES, SECOND, _span, describe, exports

SIM = 1_800_000_000 * SECOND
SHIFT = SIM - START * SECOND


def points(batches):
    """(service, metric, time, value) for every metric point sent."""
    for batch in batches:
        if batch.path == "/v1/metrics":
            for resource in ExportMetricsServiceRequest.FromString(batch.body).resource_metrics:
                for metric in resource.scope_metrics[0].metrics:
                    for p in metric.gauge.data_points:
                        yield resource.resource.attributes[0].value.string_value, metric.name, p.time_unix_nano, p.as_double


def spans(batches):
    for batch in batches:
        if batch.path == "/v1/traces":
            for resource in ExportTraceServiceRequest.FromString(batch.body).resource_spans:
                for span in resource.scope_spans[0].spans:
                    yield resource.resource.attributes[0].value.string_value, span


def test_metrics_are_shifted_and_blanks_are_not_sent(tiny_case):
    assert sorted(points(exports(tiny_case, tiny_case.metrics(), SIM))) == [
        ("carts-db", "container.memory.usage", SIM, 100),
        ("carts-db", "container.memory.usage", SIM + 3 * SECOND, 300),
        ("front-end", "container.cpu.usage", SIM, 1.5),
        ("front-end", "container.cpu.usage", SIM + SECOND, 2.5),
        ("front-end", "container.cpu.usage", SIM + 3 * SECOND, 3.5),
        ("front-end", "http.server.request.duration.p90", SIM + SECOND, 0.25),
        ("front-end", "http.server.request.duration.p90", SIM + 3 * SECOND, 0.5),
    ]


def test_logs_keep_nanoseconds_text_and_level(tiny_case):
    [batch] = [b for b in exports(tiny_case, tiny_case.metrics(), SIM) if b.path == "/v1/logs"]
    [resource] = ExportLogsServiceRequest.FromString(batch.body).resource_logs
    [record] = resource.scope_logs[0].log_records
    assert record.time_unix_nano == SIM + 250_000_001
    assert (record.body.string_value, record.severity_text) == ("hello, world", "info")
    assert [(a.key, a.value.string_value) for a in record.attributes] == [("url.path", "/cart")]


def test_spans_keep_parent_duration_and_status_and_leave_when_they_end(tiny_case):
    sent = [(b.due, *s) for b in exports(tiny_case, tiny_case.metrics(), SIM) for s in spans([b])]
    (child_due, child_service, child), (parent_due, _, parent) = sent
    assert child.parent_span_id == parent.span_id and child.trace_id == parent.trace_id
    assert child_service == "frontend"
    assert child.start_time_unix_nano == SIM + 10_000
    assert child.end_time_unix_nano - child.start_time_unix_nano == 400_000
    assert (child.status.code, parent.status.code) == (Status.STATUS_CODE_ERROR, Status.STATUS_CODE_UNSET)
    assert (child_due, parent_due) == (SIM + SECOND, SIM + 3 * SECOND)


def test_nothing_is_due_before_it_happened(tiny_case):
    batches = list(exports(tiny_case, tiny_case.metrics(), SIM, batch_s=2))
    assert [b.due for b in batches] == sorted(b.due for b in batches)
    for batch in batches:
        assert all(time < batch.due for _, _, time, _ in points([batch]))
        assert all(span.end_time_unix_nano <= batch.due for _, span in spans([batch]))


def test_labels_do_not_reach_the_telemetry(tiny_case):
    sent = b"".join(b.body for b in exports(tiny_case, tiny_case.metrics(), SIM))
    assert b"delay" not in sent and str(tiny_case.inject_time).encode() not in sent


def test_rows_without_a_time_are_counted(tiny_case):
    dropped = Counter()
    list(exports(tiny_case, tiny_case.metrics(), SIM, dropped=dropped))
    assert dropped == {"metrics": 1, "logs": 1, "traces": 1}


@pytest.mark.parametrize(
    "code, status, key",
    [
        ("0.0", Status.STATUS_CODE_UNSET, "rpc.grpc.status_code"),
        ("13.0", Status.STATUS_CODE_ERROR, "rpc.grpc.status_code"),
        ("200.0", Status.STATUS_CODE_UNSET, "http.response.status_code"),
        ("400.0", Status.STATUS_CODE_ERROR, "http.response.status_code"),
        ("503.0", Status.STATUS_CODE_ERROR, "http.response.status_code"),
    ],
)
def test_span_status(code, status, key):
    row = {"traceID": "ab" * 16, "spanID": "01" * 8, "parentSpanID": "", "operationName": "x"}
    span = _span(row | {"duration": "1", "statusCode": code}, 0)
    assert (span.status.code, span.attributes[0].key) == (status, key)


def test_unknown_column_is_an_error():
    with pytest.raises(KeyError):
        describe("carts_mystery")


@pytest.mark.parametrize("name", ["RE1-OB", "RE1-SS", "RE1-TT", "RE2-SS", "RE3-SS", "RE3-OB"])
def test_real_case_round_trips(cached_case, name):
    case = cached_case(next(c for c in split.load()["development"] if c.startswith(name)))
    metrics = case.metrics()
    sent = Counter()
    logs = 0
    for batch in exports(case, metrics, SIM, batch_s=5):
        assert len(batch.body) < 256 * 1024 or batch.points == 1
        sent.update((s, m, t) for s, m, t, _ in points([batch]))
        logs += batch.points if batch.path == "/v1/logs" else 0
    expected = Counter()
    for i, column in enumerate(metrics.columns):
        service, metric, _ = describe(column)
        times = metrics.times[np.isfinite(metrics.values[:, i])]
        expected.update((service, metric, SIM + int(t - metrics.times[0]) * SECOND) for t in times)
    assert sent == expected
    assert logs == sum(1 for _ in case.logs())


def test_record_limit_leaves_room_under_the_gateway_limit():
    assert MAX_RECORD_BYTES < 256 * 1024
