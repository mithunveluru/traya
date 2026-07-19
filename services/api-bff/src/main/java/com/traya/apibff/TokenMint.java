package com.traya.apibff;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.nio.charset.StandardCharsets;
import java.util.Date;

/** Local-dev token minting (`make token`); real deployments issue tokens from their IdP. */
public final class TokenMint {

    static final String DEV_SECRET = "traya-local-dev-secret-0123456789abcdef";

    private TokenMint() {}

    public static String mint(String secret, String tenant, String role, long ttlMillis) throws Exception {
        SignedJWT jwt = new SignedJWT(
                new JWSHeader(JWSAlgorithm.HS256),
                new JWTClaimsSet.Builder()
                        .subject("dev-user")
                        .claim("tenant", tenant)
                        .claim("role", role)
                        .expirationTime(new Date(System.currentTimeMillis() + ttlMillis))
                        .build());
        jwt.sign(new MACSigner(secret.getBytes(StandardCharsets.UTF_8)));
        return jwt.serialize();
    }

    public static void main(String[] args) throws Exception {
        String tenant = args.length > 0 ? args[0] : "tnt_local";
        String role = args.length > 1 ? args[1] : "responder";
        System.out.println(
                mint(System.getenv().getOrDefault("TRAYA_AUTH_SECRET", DEV_SECRET), tenant, role, 12 * 60 * 60_000));
    }
}
