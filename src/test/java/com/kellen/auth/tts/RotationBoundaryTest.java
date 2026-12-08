package com.kellen.auth.tts;

import com.kellen.security.identity.MutableClock;
import com.kellen.security.identity.openbao.FakeTransit;
import com.kellen.security.txn.TxnTokenVerifier;
import com.kellen.security.txn.TxnTokens;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.source.JWKSetCacheRefreshEvaluator;
import com.nimbusds.jose.jwk.source.JWKSetSource;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.text.ParseException;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 轮换边界（计划 Review Focus 4）：新钥启用后，旧钥签的令牌到期前仍能验过；新 {@code kid} 第一次出现时，验证方重取一次公钥集合。
 * 验证方照各服务的缺省做法（{@code TxnJwkSources#remote}）用 {@link JWKSourceBuilder} 的缺省值包一层，被包的来源直接取
 * {@link TxnSigningKeys#published()}，并记它被取的次数。
 *
 * @author 孙凯伦
 */
class RotationBoundaryTest {

    private static final String TRUST_DOMAIN = "github-dev";

    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-01T00:00:00Z"));

    private final FakeTransit transit = new FakeTransit(clock);

    private final TxnSigningKeys signingKeys = new TxnSigningKeys(transit, new TtsProperties(), clock, new SimpleMeterRegistry());

    private final TransitJwsSigner signer = new TransitJwsSigner(transit, "fleet-txn-token");

    private final AtomicInteger fetches = new AtomicInteger();

    private final AtomicInteger minted = new AtomicInteger();

    @Test
    void tokenSignedWithTheRetiringKeyVerifiesUntilItExpires() throws Exception {
        TxnTokenVerifier verifier = verifier();
        clock.advance(Duration.ofDays(7));
        assertThat(verifier.verify(mint()).userId()).isEqualTo("u1");
        assertThat(fetches).hasValue(1);

        transit.rotate();
        clock.advance(Duration.ofMinutes(10).minusSeconds(1));
        String retiring = mint();
        assertThat(kid(retiring)).isEqualTo("fleet-txn-token.v1");

        clock.advance(Duration.ofSeconds(1));
        String firstOfTheNewKey = mint();
        assertThat(kid(firstOfTheNewKey)).isEqualTo("fleet-txn-token.v2");

        clock.advance(Duration.ofSeconds(299));
        assertThat(verifier.verify(retiring).txn()).isEqualTo("txn-2");
        assertThat(fetches).as("旧钥签的令牌不触发重取").hasValue(1);

        assertThat(verifier.verify(firstOfTheNewKey).txn()).isEqualTo("txn-3");
        assertThat(fetches).as("新 kid 第一次出现，重取一次").hasValue(2);
        assertThat(verifier.verify(mint()).txn()).isEqualTo("txn-4");
        assertThat(fetches).hasValue(2);

        assertThat(verifier().verify(retiring).txn()).as("此刻才第一次取公钥集合的验证方也认旧钥").isEqualTo("txn-2");
    }

    private TxnTokenVerifier verifier() {
        JWKSetSource<SecurityContext> published = new JWKSetSource<>() {
            @Override
            public JWKSet getJWKSet(JWKSetCacheRefreshEvaluator refreshEvaluator, long currentTime, SecurityContext context) {
                fetches.incrementAndGet();
                return signingKeys.published();
            }

            @Override
            public void close() {
            }
        };
        JWKSource<SecurityContext> keys = JWKSourceBuilder.create(published).build();
        return new TxnTokenVerifier(keys, TRUST_DOMAIN, clock);
    }

    /** 照令牌端点的写法签一张：头部的 {@code kid} 取此刻启用的版本。 */
    private String mint() throws JOSEException {
        Instant now = clock.instant();
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer(TxnTokens.issuer(TRUST_DOMAIN))
                .audience(TRUST_DOMAIN)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(300)))
                .claim(TxnTokens.TXN, "txn-" + minted.incrementAndGet())
                .subject("u1")
                .claim(TxnTokens.SCOPE, TxnTokens.SCOPE_RPC)
                .claim(TxnTokens.REQUESTING_WORKLOAD, "spiffe://" + TRUST_DOMAIN + "/ai")
                .claim(TxnTokens.TRANSACTION_CONTEXT, Map.of(TxnTokens.TENANT_ID, "t1", TxnTokens.IDP_SUBJECT, "kc-1"))
                .build();
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).type(new JOSEObjectType(TxnTokens.TYPE))
                .keyID(signingKeys.active().kid()).build(), claims);
        jwt.sign(signer);
        return jwt.serialize();
    }

    private static String kid(String token) throws ParseException {
        return SignedJWT.parse(token).getHeader().getKeyID();
    }
}
