package com.traya.intelligence.rca;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
class RcaWiring {

    @Bean
    RootCauseRanker rootCauseRanker() {
        return new HeuristicRanker();
    }
}
