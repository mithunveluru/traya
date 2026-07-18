package com.traya.intelligence.dependency;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration
@EnableScheduling
class DependencyWiring {

    @Bean
    DependencyGraph dependencyGraph() {
        return new InMemoryDependencyGraph();
    }

    @Bean
    TraceEdgeExtractor traceEdgeExtractor() {
        return new TraceEdgeExtractor();
    }
}
