package com.kellen.auth.tts;

import com.kellen.security.oauth2.test.FakeIssuer;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;

import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 主体令牌（用户的访问令牌）的校验：签发方与 user 的资源服务器相同，只收 RS256，签发时间照资源服务器的规则核，受众按申请方的
 * 登记逐个核对，必须带 {@code user_id}（计划取舍 22）。
 *
 * @author 孙凯伦
 */
class SubjectTokenValidatorTest {

    private static FakeIssuer keycloak;

    private final SubjectTokenValidator validator = new SubjectTokenValidator(TtsTestRegistry.properties(), null, keycloak.issuer());

    @BeforeAll
    static void startIssuer() {
        keycloak = FakeIssuer.start();
    }

    @AfterAll
    static void stopIssuer() {
        keycloak.close();
    }

    @Test
    void acceptsAnAccessTokenWhoseAudienceIsRegisteredForTheRequester() {
        Jwt jwt = validator.validate(keycloak.userToken("u1"), "ai");

        assertThat(jwt.getClaimAsString("user_id")).isEqualTo("u1");
    }

    @Test
    void eachRequesterAcceptsOnlyItsOwnAudiences() {
        assertThat(validator.validate(keycloak.exchangedToken("u1"), "ai-agent").getClaimAsString("user_id")).isEqualTo("u1");

        denied(() -> validator.validate(keycloak.exchangedToken("u1"), "ai"), "wrong_audience");
        denied(() -> validator.validate(keycloak.userToken("u1"), "mcp"), "wrong_audience");
        denied(() -> validator.validate(keycloak.userToken("u1"), "dev-tools"), "wrong_audience");
    }

    @Test
    void aTokenWithoutAUserIsNoUser() {
        denied(() -> validator.validate(keycloak.machineToken("github-ai"), "ai"), "no_user");
        denied(() -> validator.validate(keycloak.token(claims -> claims.claim("user_id", " ")), "ai"), "no_user");
        denied(() -> validator.validate(keycloak.token(claims -> claims.claim("user_id", 42)), "ai"), "no_user");
    }

    @Test
    void invalidTokensAreBadSubjectTokens() {
        Instant now = Instant.now();
        Map<String, String> tokens = Map.of(
                "不是 JWT", "not-a-jwt",
                "过期", keycloak.token(claims -> claims.claim("user_id", "u1")
                        .issueTime(Date.from(now.minusSeconds(900))).expirationTime(Date.from(now.minusSeconds(600)))),
                "别的签发方", keycloak.token(claims -> claims.claim("user_id", "u1").issuer("https://keycloak.invalid/realms/other")),
                "RS512", keycloak.rs512Token("u1"),
                "HS256", keycloak.hs256Token("u1"),
                "没有签发时间", keycloak.token(claims -> claims.claim("user_id", "u1").issueTime(null)),
                "签发时间在将来", keycloak.token(claims -> claims.claim("user_id", "u1").issueTime(Date.from(now.plusSeconds(600)))
                        .expirationTime(Date.from(now.plusSeconds(900)))),
                "签名被改", tampered(keycloak.userToken("u1")));

        tokens.forEach((name, token) -> denied(() -> validator.validate(token, "ai"), "bad_subject_token"));
    }

    @Test
    void aConfiguredJwkSetUriIsUsedAndTheIssuerIsStillChecked() {
        SubjectTokenValidator withJwkSetUri = new SubjectTokenValidator(TtsTestRegistry.properties(),
                keycloak.issuer() + "/protocol/openid-connect/certs", keycloak.issuer());

        assertThat(withJwkSetUri.validate(keycloak.userToken("u1"), "ai").getClaimAsString("user_id")).isEqualTo("u1");
        denied(() -> withJwkSetUri.validate(keycloak.token(claims -> claims.claim("user_id", "u1")
                .issuer("https://keycloak.invalid/realms/other")), "ai"), "bad_subject_token");
    }

    @Test
    void anUnreachableIssuerIsATechnicalFailureNotABadToken() {
        String issuer;
        String token;
        try (FakeIssuer stopped = FakeIssuer.start()) {
            issuer = stopped.issuer();
            token = stopped.userToken("u1");
        }

        SubjectTokenValidator unreachable = new SubjectTokenValidator(TtsTestRegistry.properties(), null, issuer);

        assertThatThrownBy(() -> unreachable.validate(token, "ai"))
                .isInstanceOf(JwtException.class)
                .isNotInstanceOf(BadJwtException.class)
                .hasMessageNotContaining(token);
    }

    @Test
    void constructingDoesNotContactTheIssuer() {
        assertThatCode(() -> new SubjectTokenValidator(TtsTestRegistry.properties(), null, "https://keycloak.invalid/realms/github-dev"))
                .doesNotThrowAnyException();
    }

    private static void denied(ThrowingCallable call, String reason) {
        assertThatThrownBy(call).as(reason).isInstanceOfSatisfying(TtsDeniedException.class, e -> {
            assertThat(e.error()).isEqualTo("invalid_request");
            assertThat(e.reason()).isEqualTo(reason);
        });
    }

    /** 改签名中间的一个字符（末尾字符含填充位，改了可能不变）。 */
    private static String tampered(String token) {
        List<String> parts = List.of(token.split("\\."));
        char[] signature = parts.get(2).toCharArray();
        int middle = signature.length / 2;
        signature[middle] = signature[middle] == 'A' ? 'B' : 'A';
        return parts.get(0) + "." + parts.get(1) + "." + new String(signature);
    }
}
