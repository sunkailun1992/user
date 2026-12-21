package com.kellen.auth.tts;

import com.kellen.auth.service.AuthSecurityContextResolver;
import com.kellen.security.http.HttpAccessPolicy;
import com.kellen.security.identity.FakeIdentitySource;
import com.kellen.security.identity.IdentityProperties;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.identity.TestPki;
import com.kellen.security.identity.WorkloadIdentitySource;
import com.kellen.security.identity.openbao.TransitOperations;
import com.kellen.security.oauth2.FleetOAuth2Properties;
import com.kellen.security.oauth2.test.FakeIssuer;
import com.kellen.security.txn.FleetTxnTokenAutoConfiguration;
import com.kellen.security.txn.TxnTokenVerifier;
import com.nimbusds.jose.KeySourceException;
import com.nimbusds.jose.jwk.JWKMatcher;
import com.nimbusds.jose.jwk.JWKSelector;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.OAuth2ResourceServerProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwtException;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.Mockito.mock;

/**
 * 令牌服务的装配：只在服务身份开启时建（启动模式都是 off 时 user 照常启动、什么都不建）；开启时本服务验签用本地的公钥集合，
 * 不走网络，令牌端点用资源服务器的签发方校验主体令牌（构造时不联网），取元数据与公钥按资源服务器的
 * {@code fleet.security.oauth2.jwk-set.*} 限时。OpenBao 地址指向本机一个没有服务的端口：登录失败只记 WARN，读钥时报不可用。
 *
 * @author 孙凯伦
 */
class TtsConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(TtsConfiguration.class, TxnJwksController.class, TokenExchangeController.class)
            .withConfiguration(AutoConfigurations.of(FleetTxnTokenAutoConfiguration.class))
            .withPropertyValues("fleet.security.trust-domain=github-dev");

    @BeforeEach
    @AfterEach
    void forgetStartupModes() {
        SecurityStartupModes.resetForTests();
    }

    @Test
    void nothingIsBuiltWhileEveryLinkIsOff() {
        SecurityStartupModes.record("rpc", SecurityMode.OFF);
        SecurityStartupModes.record(HttpAccessPolicy.LINK, SecurityMode.OFF);

        runner.run(context -> assertThat(context).hasNotFailed()
                .doesNotHaveBean(TransitOperations.class)
                .doesNotHaveBean(TxnSigningKeys.class)
                .doesNotHaveBean(TransitJwsSigner.class)
                .doesNotHaveBean(TxnJwksController.class)
                .doesNotHaveBean(SubjectTokenValidator.class)
                .doesNotHaveBean(TxnTokenIssuer.class)
                .doesNotHaveBean(SecurityContextSigner.class)
                .doesNotHaveBean(TokenExchangeController.class)
                .doesNotHaveBean(FleetTxnTokenAutoConfiguration.JWK_SOURCE)
                .doesNotHaveBean(TxnTokenVerifier.class));
    }

    @Test
    void withAServiceIdentityTheServiceVerifiesWithItsOwnKeys() {
        SecurityStartupModes.record("rpc", SecurityMode.STRICT);

        runner.withBean(IdentityProperties.class, TtsConfigurationTest::identityProperties)
                .withBean(WorkloadIdentitySource.class, () -> new FakeIdentitySource(TestPki.create("github-dev"), "user"))
                .withBean(OAuth2ResourceServerProperties.class, TtsConfigurationTest::resourceServerProperties)
                .withBean(FleetOAuth2Properties.class, FleetOAuth2Properties::new)
                .withBean(AuthSecurityContextResolver.class, () -> mock(AuthSecurityContextResolver.class))
                .run(context -> {
                    assertThat(context).hasNotFailed()
                            .hasSingleBean(TransitOperations.class)
                            .hasSingleBean(TxnSigningKeys.class)
                            .hasSingleBean(TransitJwsSigner.class)
                            .hasSingleBean(TxnJwksController.class)
                            .hasSingleBean(SubjectTokenValidator.class)
                            .hasSingleBean(TxnTokenIssuer.class)
                            .hasSingleBean(SecurityContextSigner.class)
                            .hasSingleBean(TokenExchangeController.class)
                            .hasSingleBean(TxnTokenVerifier.class);
                    @SuppressWarnings("unchecked")
                    JWKSource<SecurityContext> keys = context.getBean(FleetTxnTokenAutoConfiguration.JWK_SOURCE, JWKSource.class);
                    assertThatThrownBy(() -> keys.get(new JWKSelector(new JWKMatcher.Builder().build()), null))
                            .as("读不到 Transit 时按公钥来源的约定报 KeySourceException")
                            .isInstanceOf(KeySourceException.class);
                });
    }

    /**
     * 取元数据与公钥的超时按配置绑定：读超时配成 5.5 秒（比缺省 5 秒长），签发方的元数据收下请求一直不回。不短于 5.5 秒才按“暂时
     * 取不到”放弃，说明令牌端点用的是配置的值，不是缺省或写死的 5 秒（Spring 的 JDK 请求工厂发出请求以后才开始计时，不会提前）。
     * 不卡耗时上限，另设总时限防止挂住。
     */
    @Test
    void theSubjectTokenValidatorUsesTheConfiguredKeySetTimeouts() throws IOException {
        SecurityStartupModes.record("rpc", SecurityMode.STRICT);
        Duration readTimeout = Duration.ofMillis(5500);
        try (MockWebServer keycloak = new MockWebServer(); FakeIssuer signer = FakeIssuer.start()) {
            keycloak.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    return new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE);
                }
            });
            keycloak.start(InetAddress.getByName("127.0.0.1"), 0);
            String issuer = "http://127.0.0.1:" + keycloak.getPort() + FakeIssuer.REALM_PATH;
            String token = signer.token(claims -> claims.issuer(issuer).claim("user_id", "u1"));

            runner.withBean(IdentityProperties.class, TtsConfigurationTest::identityProperties)
                    .withBean(WorkloadIdentitySource.class, () -> new FakeIdentitySource(TestPki.create("github-dev"), "user"))
                    .withBean(OAuth2ResourceServerProperties.class, () -> resourceServerProperties(issuer))
                    .withUserConfiguration(BoundFleetOAuth2Properties.class)
                    .withPropertyValues("fleet.security.oauth2.jwk-set.read-timeout=" + readTimeout.toMillis() + "ms")
                    .withBean(AuthSecurityContextResolver.class, () -> mock(AuthSecurityContextResolver.class))
                    .run(context -> {
                        SubjectTokenValidator validator = context.getBean(SubjectTokenValidator.class);

                        long started = System.nanoTime();
                        Throwable failure = assertTimeoutPreemptively(Duration.ofSeconds(15),
                                () -> catchThrowable(() -> validator.validate(token, "ai")), "元数据不回时一直等到了总时限：读超时没有生效");
                        Duration took = Duration.ofNanos(System.nanoTime() - started);

                        assertThat(failure).isInstanceOf(JwtException.class).isNotInstanceOf(BadJwtException.class);
                        assertThat(took).as("不短于配置的读超时才放弃").isGreaterThanOrEqualTo(readTimeout);
                    });
        }
    }

    /** user 的资源服务器只配签发方（user-spring.yaml）；没有服务的地址，构造时联网就会失败。 */
    private static OAuth2ResourceServerProperties resourceServerProperties() {
        return resourceServerProperties("https://keycloak.invalid/realms/github-dev");
    }

    private static OAuth2ResourceServerProperties resourceServerProperties(String issuer) {
        OAuth2ResourceServerProperties properties = new OAuth2ResourceServerProperties();
        properties.getJwt().setIssuerUri(issuer);
        return properties;
    }

    private static IdentityProperties identityProperties() {
        IdentityProperties properties = new IdentityProperties();
        properties.getOpenbao().setUri(URI.create("https://localhost:1"));
        return properties;
    }

    /** 按前缀 {@code fleet.security.oauth2} 绑定 utils 的 OAuth2 配置，同 user 运行时由 utils 的自动配置登记。 */
    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(FleetOAuth2Properties.class)
    static class BoundFleetOAuth2Properties {
    }
}
