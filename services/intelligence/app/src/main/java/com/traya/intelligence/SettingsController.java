package com.traya.intelligence;

import com.traya.intelligence.correlation.ScoringWeights;
import com.traya.intelligence.detection.Rule;
import com.traya.intelligence.detection.RuleSet;
import com.traya.intelligence.rca.HeuristicRanker;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Read-only view of the live analysis configuration. An engineer reading an
 * RCA needs to know which weights and thresholds produced it, and the answer
 * must come from the running beans rather than a copy in the docs.
 */
@RestController
class SettingsController {

    private final ScoringWeights weights;
    private final RuleSet ruleSet;

    SettingsController(ScoringWeights weights, RuleSet ruleSet) {
        this.weights = weights;
        this.ruleSet = ruleSet;
    }

    @GetMapping("/api/v1/settings")
    Map<String, Object> settings() {
        List<Map<String, Object>> rules =
                ruleSet.rules().stream().map(SettingsController::describe).toList();
        return Map.of(
                "engine_version",
                HeuristicRanker.ENGINE_VERSION,
                "weights",
                Map.of(
                        "temporal", weights.temporal(),
                        "topological", weights.topological(),
                        "strength", weights.strength(),
                        "directionality", weights.directionality()),
                "rules",
                rules);
    }

    private static Map<String, Object> describe(Rule rule) {
        Map<String, Object> described = new LinkedHashMap<>();
        described.put("name", rule.name());
        described.put("metric", rule.metricGlob());
        described.put("z", rule.zThreshold());
        described.put("worse", rule.worse().name().toLowerCase(Locale.ROOT));
        described.put("for_seconds", rule.forMillis() / 1000);
        return described;
    }
}
