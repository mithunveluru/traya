package com.traya.intelligence.rca;

import static org.assertj.core.api.Assertions.assertThat;

import com.traya.intelligence.correlation.Candidate;
import com.traya.intelligence.correlation.CorrelationResult;
import com.traya.intelligence.correlation.Evidence;
import com.traya.intelligence.correlation.ScoredCandidate;
import com.traya.intelligence.correlation.Symptom;
import java.util.List;
import org.junit.jupiter.api.Test;

class HeuristicRankerTest {

    private static final Symptom SYMPTOM = new Symptom("t1", "checkout", "latency", 1_700_000_000_000L);

    private static ScoredCandidate scored(String service, String description, double score) {
        return new ScoredCandidate(
                new Candidate(Candidate.Type.METRIC, service, description, 1_700_000_000_000L, 5, "ref"),
                score,
                List.of(new Evidence(Evidence.Type.METRIC, description, score, "ref")));
    }

    private static CorrelationResult result(ScoredCandidate... candidates) {
        return new CorrelationResult(SYMPTOM, 900_000, List.of(candidates), List.of(), List.of());
    }

    @Test
    void degradedSourcesTravelFromCorrelationToRca() {
        CorrelationResult degraded = new CorrelationResult(
                SYMPTOM, 900_000, List.of(scored("payment", "pool", 0.8)), List.of(), List.of("trace store"));
        assertThat(new HeuristicRanker().rank(degraded).degradedSources()).containsExactly("trace store");
    }

    @Test
    void dominantWinnerEarnsHighConfidence() {
        RcaResult rca = new HeuristicRanker()
                .rank(result(scored("payment", "pool exhaustion", 0.9), scored("web", "noise", 0.3)));
        assertThat(rca.topHypothesis()).isEqualTo("pool exhaustion");
        assertThat(rca.competingHypotheses()).isFalse();
        assertThat(rca.confidence()).isGreaterThanOrEqualTo(0.7);
        assertThat(rca.confidenceLabel()).isEqualTo("High");
        assertThat(rca.candidates().get(0).normalizedScore()).isEqualTo(1.0);
    }

    // the §3.6 requirement: tight races between DIFFERENT services are not certainty
    @Test
    void tightRaceBetweenServicesIsReportedAsCompeting() {
        RcaResult rca = new HeuristicRanker()
                .rank(result(scored("svc-a", "hypothesis a", 0.72), scored("svc-b", "hypothesis b", 0.70)));
        assertThat(rca.competingHypotheses()).isTrue();
        assertThat(rca.confidenceLabel()).isEqualTo("Competing");
        assertThat(rca.confidence()).isLessThan(0.7);
    }

    // corroboration is not competition: two signals blaming one service tell one story
    @Test
    void sameServiceCandidatesCorroborateInsteadOfCompeting() {
        RcaResult rca = new HeuristicRanker()
                .rank(result(scored("payment", "pool exhausted", 0.72), scored("payment", "db latency", 0.70)));
        assertThat(rca.competingHypotheses()).isFalse();
        assertThat(rca.confidenceLabel()).isEqualTo("High");
    }

    @Test
    void singleCandidateHasFullSeparation() {
        RcaResult rca = new HeuristicRanker().rank(result(scored("payment", "only one", 0.8)));
        assertThat(rca.competingHypotheses()).isFalse();
        assertThat(rca.confidence()).isEqualTo(0.8);
    }

    @Test
    void emptyCandidatesYieldNoHypothesis() {
        RcaResult rca = new HeuristicRanker().rank(result());
        assertThat(rca.topHypothesis()).isEqualTo("no hypothesis");
        assertThat(rca.confidence()).isZero();
        assertThat(rca.confidenceLabel()).isEqualTo("None");
    }

    @Test
    void engineVersionTravelsWithEveryResult() {
        assertThat(new HeuristicRanker().rank(result()).engineVersion()).isEqualTo(HeuristicRanker.ENGINE_VERSION);
    }
}
