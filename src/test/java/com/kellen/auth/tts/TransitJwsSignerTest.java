package com.kellen.auth.tts;

import com.kellen.security.identity.MutableClock;
import com.kellen.security.identity.openbao.FakeTransit;
import com.kellen.security.identity.openbao.TransitKey;
import com.kellen.security.identity.openbao.TransitOperations;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSObject;
import com.nimbusds.jose.Payload;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import org.junit.jupiter.api.Test;

import java.security.interfaces.ECPublicKey;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 经 Transit 签 ES256：签名是 64 字节的 R‖S（RFC 7518 第 3.4 节），版本取自头部的 {@code kid}。
 *
 * @author 孙凯伦
 */
class TransitJwsSignerTest {

    private final FakeTransit transit = new FakeTransit(new MutableClock(Instant.parse("2026-12-01T00:00:00Z")));

    @Test
    void producesAnEs256SignatureThatNimbusVerifies() throws Exception {
        JWSObject jws = signed("fleet-txn-token.v1", new TransitJwsSigner(transit, "fleet-txn-token"));

        JWSObject parsed = JWSObject.parse(jws.serialize());
        assertThat(parsed.getSignature().decode()).hasSize(64);
        assertThat(parsed.verify(new ECDSAVerifier(publicKey(1)))).isTrue();
    }

    @Test
    void signsWithTheVersionNamedByTheKid() throws Exception {
        transit.rotate();
        RecordingTransit recording = new RecordingTransit(transit);

        JWSObject jws = signed("fleet-txn-token.v2", new TransitJwsSigner(recording, "fleet-txn-token"));

        assertThat(recording.versions).containsExactly(2);
        assertThat(JWSObject.parse(jws.serialize()).verify(new ECDSAVerifier(publicKey(2)))).isTrue();
        assertThat(JWSObject.parse(jws.serialize()).verify(new ECDSAVerifier(publicKey(1)))).isFalse();
    }

    @Test
    void refusesAKidOfAnotherKeyOrWithoutAVersion() {
        RecordingTransit recording = new RecordingTransit(transit);
        TransitJwsSigner signer = new TransitJwsSigner(recording, "fleet-txn-token");
        byte[] signingInput = "e30.e30".getBytes(java.nio.charset.StandardCharsets.US_ASCII);

        for (String kid : new String[]{"other-key.v1", "other-txn-token.v1", "fleet-txn-token", "fleet-txn-token.v",
                "fleet-txn-token.v0", "fleet-txn-token.v01", "fleet-txn-token.vx", "fleet-txn-token.v-1",
                "fleet-txn-token.v1x", "fleet-txn-tokenXv1", "fleet-txn-token.v9999999999", null}) {
            JWSHeader header = new JWSHeader.Builder(JWSAlgorithm.ES256).keyID(kid).build();
            assertThatThrownBy(() -> signer.sign(header, signingInput)).as(String.valueOf(kid))
                    .isExactlyInstanceOf(JOSEException.class)
                    .hasMessageContaining("kid");
        }
        assertThat(recording.versions).as("没有请求 Transit 签名").isEmpty();
    }

    @Test
    void supportsOnlyEs256() {
        TransitJwsSigner signer = new TransitJwsSigner(transit, "fleet-txn-token");

        assertThat(signer.supportedJWSAlgorithms()).containsExactly(JWSAlgorithm.ES256);
        assertThatThrownBy(() -> new JWSObject(new JWSHeader.Builder(JWSAlgorithm.ES384).keyID("fleet-txn-token.v1").build(),
                new Payload("{}")).sign(signer)).isInstanceOf(JOSEException.class);
    }

    private static JWSObject signed(String kid, TransitJwsSigner signer) throws JOSEException {
        JWSObject jws = new JWSObject(new JWSHeader.Builder(JWSAlgorithm.ES256).keyID(kid).build(), new Payload("{\"txn\":\"t-1\"}"));
        jws.sign(signer);
        return jws;
    }

    private ECPublicKey publicKey(int version) {
        return transit.readKey("fleet-txn-token").versions().get(version).publicKey();
    }

    /** 记下签名时请求的版本，其余照转。 */
    private static final class RecordingTransit implements TransitOperations {

        private final TransitOperations delegate;

        private final List<Integer> versions = new ArrayList<>();

        private RecordingTransit(TransitOperations delegate) {
            this.delegate = delegate;
        }

        @Override
        public byte[] signJws(String key, int version, byte[] signingInput) {
            versions.add(version);
            return delegate.signJws(key, version, signingInput);
        }

        @Override
        public TransitKey readKey(String key) {
            return delegate.readKey(key);
        }
    }
}
