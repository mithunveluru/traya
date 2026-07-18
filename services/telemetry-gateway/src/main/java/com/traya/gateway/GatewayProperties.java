package com.traya.gateway;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** authTokens is a "token=tenant,..." spec; yaml map keys cannot carry env placeholders. */
@ConfigurationProperties(prefix = "traya.gateway")
public record GatewayProperties(String authTokens, int maxInFlight, int grpcPort) {

    public GatewayProperties {
        authTokens = authTokens == null ? "" : authTokens;
        if (maxInFlight < 0) {
            throw new IllegalArgumentException("maxInFlight must be >= 0");
        }
    }
}
