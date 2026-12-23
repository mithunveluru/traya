package com.traya.intelligence.correlation;

/** The calls of one service that ended in one bucket of time; no dependency means the requests it received. */
record SpanBucket(
        String service,
        String dependency,
        long endMillis,
        long requests,
        long errors,
        long rateLimited,
        double p95Millis) {}
