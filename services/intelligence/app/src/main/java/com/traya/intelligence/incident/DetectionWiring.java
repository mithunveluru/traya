package com.traya.intelligence.incident;

import com.traya.intelligence.detection.RuleSet;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;

@Configuration
class DetectionWiring {

    @Bean
    RuleSet ruleSet(@Value("${traya.detection.rules:classpath:detection-rules.yml}") Resource rules)
            throws IOException {
        return RuleSet.parse(rules.getContentAsString(StandardCharsets.UTF_8));
    }
}
