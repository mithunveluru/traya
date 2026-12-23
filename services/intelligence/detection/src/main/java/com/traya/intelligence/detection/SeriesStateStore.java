package com.traya.intelligence.detection;

import java.util.Collection;
import java.util.Map;

/**
 * Where per-series detector state lives between evaluations.
 *
 * <p>Detector state is shared, not process-local: any replica may evaluate any
 * series after a scheduler handoff, and a pending FOR window must survive that
 * move. Both operations are batched because a tick touches every tracked
 * series at once.
 *
 * <p>Implementations expire idle series on their own; callers never delete.
 */
public interface SeriesStateStore {

    /**
     * Loads the snapshot for each key that has one.
     *
     * @param seriesKeys keys to load; an empty collection returns an empty map
     * @return snapshots by series key, omitting keys with no stored state
     */
    Map<String, SeriesState.Snapshot> load(Collection<String> seriesKeys);

    /**
     * Persists each snapshot, replacing any previous state for that key and
     * refreshing its idle expiry.
     *
     * @param snapshots snapshots by series key; an empty map is a no-op
     */
    void save(Map<String, SeriesState.Snapshot> snapshots);
}
