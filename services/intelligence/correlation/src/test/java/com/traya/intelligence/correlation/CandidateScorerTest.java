package com.traya.intelligence.correlation;

import static org.assertj.core.api.Assertions.assertThat;

import com.traya.intelligence.dependency.DependencyGraph;
import com.traya.intelligence.dependency.EdgeObservation;
import com.traya.intelligence.dependency.InMemoryDependencyGraph;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class CandidateScorerTest {

    private static final long ONSET = 1_700_000_000_000L;
    private static final long SETTLE = 2 * 60 * 1_000;
    private static final Symptom SYMPTOM = new Symptom("t1", "checkout", "latency.p99", ONSET);

    // edge → checkout → payment → db, so payment is upstream? no: payment is DOWNSTREAM of checkout
    private static DependencyGraph graph() {
        InMemoryDependencyGraph graph = new InMemoryDependencyGraph();
        graph.observe(new EdgeObservation("t1", "edge", "checkout", ONSET, 5, false));
        graph.observe(new EdgeObservation("t1", "checkout", "payment", ONSET, 5, false));
        graph.observe(new EdgeObservation("t1", "payment", "db:postgres", ONSET, 5, false));
        return graph;
    }

    private static Candidate metric(String service, long ts, double z) {
        return new Candidate(Candidate.Type.METRIC, service, service + " anomaly", ts, z, service);
    }

    @Test
    void justBeforeOnsetBeatsLongBeforeAndAfter() {
        CandidateScorer scorer = new CandidateScorer(ScoringWeights.DEFAULT);
        double justBefore = scorer.temporal(ONSET, ONSET - 60_000, SETTLE);
        double longBefore = scorer.temporal(ONSET, ONSET - 14 * 60_000, SETTLE);
        double inSettle = scorer.temporal(ONSET, ONSET + 60_000, SETTLE);
        double late = scorer.temporal(ONSET, ONSET + SETTLE + 1, SETTLE);
        assertThat(justBefore).isGreaterThan(longBefore).isGreaterThan(inSettle);
        assertThat(inSettle).isGreaterThan(late);
        assertThat(late).isZero();
    }

    @Test
    void strengthSaturatesAndChangesAreNeutral() {
        CandidateScorer scorer = new CandidateScorer(ScoringWeights.DEFAULT);
        assertThat(scorer.strength(metric("s", ONSET, 4))).isEqualTo(0.5);
        assertThat(scorer.strength(metric("s", ONSET, 100))).isEqualTo(1.0);
        assertThat(scorer.strength(new Candidate(Candidate.Type.CHANGE, "s", "deploy", ONSET, 0, "e")))
                .isEqualTo(0.5);
    }

    // the acceptance-criteria case: the failing provider (plausible source) must
    // outrank the consumer (co-victim) — ARCHITECTURE §1.3: payment breaks, checkout suffers
    @Test
    void providerCandidateOutranksConsumerVictim() {
        Symptom paymentSymptom = new Symptom("t1", "payment", "latency.p99", ONSET);
        List<ScoredCandidate> ranked = new CandidateScorer(ScoringWeights.DEFAULT)
                .score(
                        paymentSymptom,
                        List.of(
                                metric("checkout", ONSET - 60_000, 5), // consumer calling payment
                                metric("db:postgres", ONSET - 60_000, 5)), // provider payment depends on
                        graph(),
                        SETTLE);
        // identical except direction: the dependency wins over the caller
        assertThat(ranked.get(0).candidate().service()).isEqualTo("db:postgres");
        assertThat(ranked.get(0).score()).isGreaterThan(ranked.get(1).score());
    }

    /**
     * The regression that motivated the scoring split: an integration must not
     * have to hide its own signals to get a correct answer. A knock-on anomaly
     * on the victim service has to lose to the provider that actually failed,
     * even when both are equally strong and equally timed.
     */
    @Test
    void providerFailureOutranksCoSymptomOnTheVictimService() {
        Symptom paymentSymptom = new Symptom("t1", "payment", "requests.denied", ONSET);
        List<ScoredCandidate> ranked = new CandidateScorer(ScoringWeights.DEFAULT)
                .score(
                        paymentSymptom,
                        List.of(
                                // a second metric on the victim itself — an effect of the outage
                                metric("payment", ONSET - 60_000, 6),
                                // the dependency that actually broke
                                metric("db:postgres", ONSET - 60_000, 6)),
                        graph(),
                        SETTLE);
        assertThat(ranked.get(0).candidate().service()).isEqualTo("db:postgres");
        assertThat(ranked.get(0).score()).isGreaterThan(ranked.get(1).score());
    }

    @Test
    void aFailedCallMakesItsTargetAProviderWithoutAnEdgeInTheGraph() {
        Candidate named = new Candidate(
                Candidate.Type.TRACE, "api.bank.test", "checkout", "failed calls", ONSET - 60_000, 6, "r");
        List<ScoredCandidate> ranked = new CandidateScorer(ScoringWeights.DEFAULT)
                .score(SYMPTOM, List.of(named, metric("payment", ONSET - 60_000, 6)), graph(), SETTLE);
        assertThat(ranked.get(0).score()).isEqualTo(ranked.get(1).score());
    }

    @Test
    void oneFailedCallDoesNotLiftTheOtherEvidenceOfItsTarget() {
        Candidate callback =
                new Candidate(Candidate.Type.TRACE, "edge", "checkout", "failed calls", ONSET - 1_000, 0.4, "r");
        List<ScoredCandidate> ranked = new CandidateScorer(ScoringWeights.DEFAULT)
                .score(
                        SYMPTOM,
                        List.of(callback, metric("edge", ONSET - 1_000, 100), metric("payment", ONSET - 1_000, 6)),
                        graph(),
                        SETTLE);
        assertThat(ranked.get(0).candidate().service()).isEqualTo("payment");
    }

    /** But a deploy on the victim itself stays a first-class suspect. */
    @Test
    void changeOnTheVictimServiceRemainsAStrongCandidate() {
        Symptom paymentSymptom = new Symptom("t1", "payment", "requests.denied", ONSET);
        CandidateScorer scorer = new CandidateScorer(ScoringWeights.DEFAULT);
        Candidate deploy = new Candidate(Candidate.Type.CHANGE, "payment", "deploy v9", ONSET - 30_000, 0, "e");
        Candidate coSymptom = metric("payment", ONSET - 30_000, 6);
        assertThat(scorer.directionality(paymentSymptom, deploy, Set.of("db:postgres"), Set.of("checkout")))
                .isGreaterThan(
                        scorer.directionality(paymentSymptom, coSymptom, Set.of("db:postgres"), Set.of("checkout")));
    }

    @Test
    void deterministicGivenFixedInput() {
        List<Candidate> candidates = List.of(
                metric("payment", ONSET - 120_000, 7),
                metric("edge", ONSET - 60_000, 4),
                new Candidate(Candidate.Type.CHANGE, "checkout", "deploy v2", ONSET - 90_000, 0, "e1"));
        CandidateScorer scorer = new CandidateScorer(ScoringWeights.DEFAULT);
        List<ScoredCandidate> first = scorer.score(SYMPTOM, candidates, graph(), SETTLE);
        List<ScoredCandidate> second = scorer.score(SYMPTOM, candidates, graph(), SETTLE);
        assertThat(first).isEqualTo(second);
    }

    // sensitivity: a small weight nudge must not flip a decisive ranking (no cliffs)
    @Test
    void smallWeightChangeKeepsClearWinner() {
        List<Candidate> candidates = List.of(
                new Candidate(Candidate.Type.CHANGE, "checkout", "deploy v2", ONSET - 60_000, 0, "e1"),
                metric("db:postgres", ONSET - 13 * 60_000, 3.2));
        String winner = new CandidateScorer(ScoringWeights.DEFAULT)
                .score(SYMPTOM, candidates, graph(), SETTLE)
                .get(0)
                .candidate()
                .service();
        String nudgedWinner = new CandidateScorer(new ScoringWeights(0.30, 0.30, 0.20, 0.20))
                .score(SYMPTOM, candidates, graph(), SETTLE)
                .get(0)
                .candidate()
                .service();
        assertThat(nudgedWinner).isEqualTo(winner);
    }

    @Test
    void everyScoredCandidateCarriesEvidence() {
        List<ScoredCandidate> ranked = new CandidateScorer(ScoringWeights.DEFAULT)
                .score(SYMPTOM, List.of(metric("payment", ONSET - 60_000, 6)), graph(), SETTLE);
        assertThat(ranked.get(0).evidence()).isNotEmpty();
        assertThat(ranked.get(0).evidence().get(0).description()).contains("min before onset");
    }
}
