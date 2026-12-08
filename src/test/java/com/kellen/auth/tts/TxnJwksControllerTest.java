package com.kellen.auth.tts;

import com.kellen.security.identity.MutableClock;
import com.kellen.security.identity.openbao.FakeTransit;
import com.kellen.security.identity.openbao.TransitKey;
import com.kellen.security.identity.openbao.TransitOperations;
import com.kellen.security.identity.openbao.TransitUnavailableException;
import com.kellen.security.txn.TxnTokens;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 公钥集合端点（RFC 7517）：只给公钥；读不到 Transit 时回 503。
 *
 * @author 孙凯伦
 */
class TxnJwksControllerTest {

    private static final MediaType JWK_SET = MediaType.parseMediaType("application/jwk-set+json");

    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-01T00:00:00Z"));

    @Test
    void servesOnlyPublicKeys() throws Exception {
        FakeTransit transit = new FakeTransit(clock);
        transit.rotate();

        MvcResult result = mockMvc(transit).perform(get(TxnTokens.JWKS_PATH).accept(JWK_SET, MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(JWK_SET))
                .andReturn();

        String body = result.getResponse().getContentAsString();
        JWKSet served = JWKSet.parse(body);
        assertThat(served.getKeys()).extracting(JWK::getKeyID)
                .containsExactlyInAnyOrder("fleet-txn-token.v1", "fleet-txn-token.v2");
        assertThat(served.getKeys()).noneMatch(JWK::isPrivate);
        assertThat(body).doesNotContain("\"d\"");
    }

    @Test
    void answersServiceUnavailableWhenTransitCannotBeRead() throws Exception {
        TransitOperations down = new TransitOperations() {
            @Override
            public byte[] signJws(String key, int version, byte[] signingInput) {
                throw new TransitUnavailableException("测试：OpenBao 不可用");
            }

            @Override
            public TransitKey readKey(String key) {
                throw new TransitUnavailableException("测试：OpenBao 不可用");
            }
        };

        mockMvc(down).perform(get(TxnTokens.JWKS_PATH).accept(JWK_SET, MediaType.APPLICATION_JSON))
                .andExpect(status().isServiceUnavailable());
    }

    private MockMvc mockMvc(TransitOperations transit) {
        TxnSigningKeys keys = new TxnSigningKeys(transit, new TtsProperties(), clock, new SimpleMeterRegistry());
        return MockMvcBuilders.standaloneSetup(new TxnJwksController(keys)).build();
    }
}
