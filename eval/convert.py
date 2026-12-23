"""A case as OTLP export requests, moved in time by a constant and otherwise unchanged."""

import heapq
import itertools
from collections import Counter, defaultdict
from typing import Iterator, NamedTuple

import numpy as np
from opentelemetry.proto.collector.logs.v1.logs_service_pb2 import ExportLogsServiceRequest
from opentelemetry.proto.collector.metrics.v1.metrics_service_pb2 import ExportMetricsServiceRequest
from opentelemetry.proto.collector.trace.v1.trace_service_pb2 import ExportTraceServiceRequest
from opentelemetry.proto.common.v1.common_pb2 import AnyValue, KeyValue
from opentelemetry.proto.logs.v1.logs_pb2 import LogRecord
from opentelemetry.proto.trace.v1.trace_pb2 import Span, Status

from dataset import Case, Metrics

SECOND = 1_000_000_000

# column suffix: (metric name, unit). Chosen for what the quantity is, see README.
METRIC_NAMES = {
    "cpu": ("container.cpu.usage", ""),
    "mem": ("container.memory.usage", "By"),
    "diskio": ("container.disk.io", ""),
    "socket": ("container.sockets", "{socket}"),
    "load": ("http.server.request.rate", "{request}/s"),
    "workload": ("http.server.request.rate", "{request}/s"),
    "error": ("http.server.error.rate", "{request}/s"),
    "latency": ("http.server.request.duration", "s"),
    "latency-50": ("http.server.request.duration.p50", "s"),
    "latency-90": ("http.server.request.duration.p90", "s"),
}
# RE2-OB spans call it frontendservice while its metrics and logs, and all of RE3-OB, say frontend
SPAN_SERVICE = {"frontendservice": "frontend"}

# the gateway's default codec refuses bodies over 256 KiB
MAX_RECORD_BYTES = 180_000


class Export(NamedTuple):
    due: int  # shifted Unix nanoseconds at which every record inside has happened
    path: str
    points: int
    body: bytes


def describe(column: str) -> tuple[str, str, str]:
    """(service, metric name, unit). An unknown suffix is a KeyError, not a guess."""
    service, suffix = column.rsplit("_", 1)
    return service, *METRIC_NAMES[suffix]


def exports(
    case: Case, metrics: Metrics, sim_start_ns: int, batch_s: int = 1, dropped: Counter | None = None
) -> Iterator[Export]:
    """Everything in the case in sending order, its first metric sample landing on sim_start_ns.

    `dropped` collects how many source rows had no time, per signal.
    """
    dropped = Counter() if dropped is None else dropped
    dropped["metrics"] += metrics.dropped
    start = int(metrics.times[0]) * SECOND
    shift = sim_start_ns - start
    batch = batch_s * SECOND
    return heapq.merge(
        _metric_exports(metrics, start, shift, batch),
        _record_exports("/v1/logs", _log_records(case.logs(), shift, dropped), sim_start_ns, batch),
        _record_exports("/v1/traces", _span_records(case.traces(), shift, dropped), sim_start_ns, batch),
        key=lambda export: export.due,
    )


def _string(key: str, value: str) -> KeyValue:
    return KeyValue(key=key, value=AnyValue(string_value=value))


def _metric_exports(metrics: Metrics, start: int, shift: int, batch: int) -> Iterator[Export]:
    columns = defaultdict(list)
    for i, column in enumerate(metrics.columns):
        service, name, unit = describe(column)
        columns[service].append((i, name, unit))
    times = metrics.times * SECOND
    windows = (times - start) // batch
    for window in np.unique(windows):
        rows = np.flatnonzero(windows == window)
        request, points = ExportMetricsServiceRequest(), 0
        for service, members in columns.items():
            resource = None
            for i, name, unit in members:
                present = [r for r in rows if np.isfinite(metrics.values[r, i])]
                if not present:
                    continue
                if resource is None:
                    resource = request.resource_metrics.add()
                    resource.resource.attributes.append(_string("service.name", service))
                    scope = resource.scope_metrics.add()
                gauge = scope.metrics.add(name=name, unit=unit).gauge
                for r in present:
                    gauge.data_points.add(time_unix_nano=int(times[r]) + shift, as_double=metrics.values[r, i])
                points += len(present)
        if points:
            due = start + shift + (int(window) + 1) * batch
            yield Export(due, "/v1/metrics", points, request.SerializeToString())


def _log_records(rows, shift: int, dropped: Counter):
    for row in rows:
        if not row["timestamp"]:
            dropped["logs"] += 1
            continue
        at = int(row["timestamp"]) + shift
        record = LogRecord(time_unix_nano=at, body=AnyValue(string_value=row["message"]))
        record.severity_text = row.get("level") or ""
        for column, key in (("req_path", "url.path"), ("error", "error")):
            if row.get(column):
                record.attributes.append(_string(key, row[column]))
        yield at, row["container_name"], record


def _span_records(rows, shift: int, dropped: Counter):
    """Spans in the order they end, which is when an SDK exports them. Rows come sorted by start millisecond."""
    open_spans, order = [], itertools.count()
    for row in rows:
        if not row["startTime"]:
            dropped["traces"] += 1
            continue
        # startTime and duration are microseconds
        begin = int(row["startTime"]) * 1_000 + shift
        while open_spans and open_spans[0][0] < begin - 1_000_000:
            yield _ended(heapq.heappop(open_spans))
        span = _span(row, begin)
        service = SPAN_SERVICE.get(row["serviceName"], row["serviceName"])
        heapq.heappush(open_spans, (span.end_time_unix_nano, next(order), service, span))
    while open_spans:
        yield _ended(heapq.heappop(open_spans))


def _ended(entry):
    end, _, service, span = entry
    return end, service, span


def _span(row: dict, begin: int) -> Span:
    span = Span(
        trace_id=bytes.fromhex(row["traceID"]),
        span_id=bytes.fromhex(row["spanID"]),
        parent_span_id=bytes.fromhex(row["parentSpanID"]),
        name=row["operationName"],
        start_time_unix_nano=begin,
        end_time_unix_nano=begin + int(float(row["duration"]) * 1_000),
    )
    if row["statusCode"]:
        # gRPC codes stop at 16; the rest are HTTP
        code = int(float(row["statusCode"]))
        http = code >= 100
        key = "http.response.status_code" if http else "rpc.grpc.status_code"
        span.attributes.append(KeyValue(key=key, value=AnyValue(int_value=code)))
        if code >= 400 or 0 < code < 100:
            span.status.code = Status.STATUS_CODE_ERROR
    return span


def _record_exports(path: str, records, sim_start: int, batch: int) -> Iterator[Export]:
    for window, group in itertools.groupby(records, key=lambda record: (record[0] - sim_start) // batch):
        due = sim_start + (window + 1) * batch
        chunk, size = [], 0
        for _, service, record in group:
            if chunk and size + record.ByteSize() > MAX_RECORD_BYTES:
                yield _record_export(due, path, chunk)
                chunk, size = [], 0
            chunk.append((service, record))
            size += record.ByteSize()
        yield _record_export(due, path, chunk)


def _record_export(due: int, path: str, chunk) -> Export:
    by_service = defaultdict(list)
    for service, record in chunk:
        by_service[service].append(record)
    request = ExportLogsServiceRequest() if path == "/v1/logs" else ExportTraceServiceRequest()
    for service, members in by_service.items():
        if path == "/v1/logs":
            resource = request.resource_logs.add()
            resource.scope_logs.add().log_records.extend(members)
        else:
            resource = request.resource_spans.add()
            resource.scope_spans.add().spans.extend(members)
        resource.resource.attributes.append(_string("service.name", service))
    return Export(due, path, len(chunk), request.SerializeToString())
