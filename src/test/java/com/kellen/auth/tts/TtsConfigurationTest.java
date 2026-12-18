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
import com.kellen.security.txn.FleetTxnTokenAutoConfiguration;
import com.kellen.security.txn.TxnTokenVerifier;
import com.nimbusds.jose.KeySourceException;
import com.nimbusds.jose.jwk.JWKMatcher;
import com.nimbusds.jose.jwk.JWKSelector;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.OAuth2ResourceServerProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * 令牌服务的装配：只在服务身份开启时建（启动模式都是 off 时 user 照常启动、什么都不建）；开启时本服务验签用本地的公钥集合，
 * 不走网络，令牌端点用资源服务器的签发方校验主体令牌（构造时不联网）。OpenBao 地址指向本机一个没有服务的端口：登录失败只记
 * WARN，读钥时报不可用。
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

    /** user 的资源服务器只配签发方（user-spring.yaml）；没有服务的地址，构造时联网就会失败。 */
    private static OAuth2ResourceServerProperties resourceServerProperties() {
        OAuth2ResourceServerProperties properties = new OAuth2ResourceServerProperties();
        properties.getJwt().setIssuerUri("https://keycloak.invalid/realms/github-dev");
        return properties;
    }

    private static IdentityProperties identityProperties() {
        IdentityProperties properties = new IdentityProperties();
        properties.getOpenbao().setUri(URI.create("https://localhost:1"));
        return properties;
    }
}
