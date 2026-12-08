package com.kellen.auth.tts;

import com.kellen.security.identity.MutableClock;
import com.kellen.security.identity.openbao.FakeTransit;
import com.kellen.security.identity.openbao.TransitKey;
import com.kellen.security.identity.openbao.TransitOperations;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 签名钥的轮换阶段：按 Transit 各版本的创建时间算出用哪个版本签名、公钥集合里有哪些版本（OIDC Core 第 10.1.1 节）。
 *
 * @author 孙凯伦
 */
@ExtendWith(OutputCaptureExtension.class)
class TxnSigningKeysTest {

    private static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");

    private final MutableClock clock = new MutableClock(T0);

    /** 建钥：v1 的创建时间是 T0。 */
    private final FakeTransit transit = new FakeTransit(clock);

    @Test
    void aNewKeyIsUsedImmediately() {
        TxnSigningKeys keys = keys(transit);

        assertThat(keys.active()).isEqualTo(new TxnSigningKeys.ActiveKey("fleet-txn-token.v1", 1));
        assertThat(kids(keys.published())).containsExactly("fleet-txn-token.v1");
    }

    @Test
    void aNewVersionIsPublishedAtOnceAndUsedAfterTheLead() {
        clock.advance(Duration.ofDays(7));
        transit.rotate();
        TxnSigningKeys keys = keys(transit);

        clock.advance(Duration.ofSeconds(1));
        assertThat(kids(keys.published())).containsExactlyInAnyOrder("fleet-txn-token.v1", "fleet-txn-token.v2");
        assertThat(keys.active().version()).isEqualTo(1);

        clock.advance(Duration.ofMinutes(10).minusSeconds(2));
        assertThat(keys.active().version()).isEqualTo(1);

        clock.advance(Duration.ofSeconds(1));
        assertThat(keys.active()).isEqualTo(new TxnSigningKeys.ActiveKey("fleet-txn-token.v2", 2));
    }

    @Test
    void theReplacedVersionStaysForOneTokenLifetimePlusSkew() {
        clock.advance(Duration.ofDays(7));
        transit.rotate();
        TxnSigningKeys keys = keys(transit);

        clock.advance(Duration.ofMinutes(10).plusSeconds(359));
        assertThat(kids(keys.published())).containsExactlyInAnyOrder("fleet-txn-token.v1", "fleet-txn-token.v2");

        clock.advance(Duration.ofSeconds(2));
        assertThat(kids(keys.published())).containsExactly("fleet-txn-token.v2");
    }

    @Test
    void twoInstancesAgreeOnTheActiveKey() {
        TxnSigningKeys first = keys(transit);
        TxnSigningKeys second = keys(transit);
        clock.advance(Duration.ofDays(7));
        first.active();

        clock.advance(Duration.ofSeconds(30));
        transit.rotate();
        clock.advance(Duration.ofSeconds(1));
        second.active();

        for (int step = 0; step < 200; step++) {
            assertThat(first.active()).as("第 %d 步", step).isEqualTo(second.active());
            clock.advance(Duration.ofSeconds(7));
        }
        assertThat(first.active().version()).isEqualTo(2);
    }

    @Test
    void transitIsReadAtMostOncePerMinute() {
        CountingTransit counting = new CountingTransit(transit);
        TxnSigningKeys keys = keys(counting);

        for (int i = 0; i < 6; i++) {
            keys.active();
            keys.published();
            clock.advance(Duration.ofSeconds(9));
        }
        assertThat(counting.reads).hasValue(1);

        clock.advance(Duration.ofSeconds(6));
        keys.published();
        assertThat(counting.reads).hasValue(2);
    }

    @Test
    void jwksEntriesCarryTheRfc7518Fields() throws Exception {
        JWKSet published = keys(transit).published();

        assertThat(published.getKeys()).singleElement().satisfies(jwk -> {
            assertThat(jwk.toJSONObject())
                    .containsEntry("kty", "EC")
                    .containsEntry("crv", "P-256")
                    .containsKeys("x", "y")
                    .containsEntry("kid", "fleet-txn-token.v1")
                    .containsEntry("use", "sig")
                    .containsEntry("alg", "ES256")
                    .doesNotContainKey("d");
            assertThat(((ECKey) jwk).toECPublicKey())
                    .isEqualTo(transit.readKey("fleet-txn-token").versions().get(1).publicKey());
        });
    }

    @Test
    void theActiveVersionIsAGauge() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        TxnSigningKeys keys = new TxnSigningKeys(transit, properties(), clock, registry);
        keys.active();
        assertThat(registry.get("fleet.tts.signing.key.active.version").gauge().value()).isEqualTo(1);

        transit.rotate();
        clock.advance(Duration.ofMinutes(10));
        keys.published();
        assertThat(registry.get("fleet.tts.signing.key.active.version").gauge().value()).isEqualTo(2);
    }

    @Test
    void logsOneInfoLineWhenTheActiveVersionChanges(CapturedOutput output) {
        TxnSigningKeys keys = keys(transit);
        transit.rotate();
        clock.advance(Duration.ofMinutes(10));
        for (int i = 0; i < 5; i++) {
            keys.active();
            keys.published();
            clock.advance(Duration.ofSeconds(30));
        }

        assertThat(occurrences(output.getOut(), "签名钥 fleet-txn-token 启用版本 2")).isEqualTo(1);
    }

    private TxnSigningKeys keys(TransitOperations transitOperations) {
        return new TxnSigningKeys(transitOperations, properties(), clock, new SimpleMeterRegistry());
    }

    static TtsProperties properties() {
        return new TtsProperties();
    }

    private static List<String> kids(JWKSet set) {
        return set.getKeys().stream().map(JWK::getKeyID).toList();
    }

    private static int occurrences(String text, String part) {
        return text.split(java.util.regex.Pattern.quote(part), -1).length - 1;
    }

    /** 记下读钥次数，其余照转。 */
    private static final class CountingTransit implements TransitOperations {

        private final TransitOperations delegate;

        private final AtomicInteger reads = new AtomicInteger();

        private CountingTransit(TransitOperations delegate) {
            this.delegate = delegate;
        }

        @Override
        public byte[] signJws(String key, int version, byte[] signingInput) {
            return delegate.signJws(key, version, signingInput);
        }

        @Override
        public TransitKey readKey(String key) {
            reads.incrementAndGet();
            return delegate.readKey(key);
        }
    }
}
