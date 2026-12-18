package com.kellen.auth.tts;

import com.kellen.auth.service.AuthSecurityContextResolver;
import com.kellen.auth.support.ResourceServerTestConfiguration;
import com.kellen.security.http.HttpAccessPolicy;
import com.kellen.security.http.HttpSecurityPolicy;
import com.kellen.security.http.HttpSecurityPolicySource;
import com.kellen.security.http.servlet.FleetHttpPeerIdentityAutoConfiguration;
import com.kellen.security.identity.MutableClock;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.identity.TestPki;
import com.kellen.security.identity.openbao.FakeTransit;
import com.kellen.security.oauth2.FleetOAuth2Properties;
import com.kellen.security.txn.TxnTokens;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.x509;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 令牌端点前面的两道关（计划取舍 5、21）：第二期的 servlet 身份过滤器按路由 {@code user-tts} 只放登记的调用方（strict），
 * 资源服务器对 {@code /internal/tts/**} 不要访问令牌。请求经过真实的 Spring Security 过滤器链；对端证书照 TLS 握手的结果写进请求属性。
 *
 * @author 孙凯伦
 */
@SpringBootTest(classes = TtsRouteWhitelistTest.Config.class, webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {"spring.config.name=tts-route-isolated", "spring.application.name=user",
                "spring.cloud.nacos.config.enabled=false", "spring.cloud.nacos.discovery.enabled=false",
                "spring.cloud.nacos.config.import-check.enabled=false", "spring.cloud.discovery.enabled=false",
                "spring.security.oauth2.resourceserver.jwt.issuer-uri=https://keycloak.invalid/realms/github-dev",
                "fleet.security.oauth2.permit-paths[0]=/actuator/health/**",
                "fleet.security.oauth2.permit-paths[1]=/v3/api-docs/**",
                "fleet.security.oauth2.permit-paths[2]=/swagger-ui/**",
                "fleet.security.oauth2.permit-paths[3]=/error",
                "fleet.security.oauth2.permit-paths[4]=/internal/tts/**",
                "fleet.security.trust-domain=github-dev",
                "fleet.security.http.mode=strict",
                "fleet.security.http.management-callers[0]=prometheus",
                "fleet.security.http.default-callers[0]=gateway",
                "fleet.security.http.routes.user-tts.service=user",
                "fleet.security.http.routes.user-tts.paths[0]=/internal/tts/**",
                "fleet.security.http.routes.user-tts.callers[0]=ai",
                "fleet.security.http.routes.user-tts.callers[1]=dev-tools"})
class TtsRouteWhitelistTest {

    private static final TestPki PKI = TestPki.create("github-dev");

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private SimpleMeterRegistry tokens;

    private MockMvc mvc;

    @BeforeAll
    static void strictHttpStartup() {
        SecurityStartupModes.resetForTests();
        SecurityStartupModes.record(HttpAccessPolicy.LINK, SecurityMode.STRICT);
    }

    @AfterAll
    static void resetStartupModes() {
        SecurityStartupModes.resetForTests();
    }

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    @Test
    void callersOutsideTheRouteAreRejectedBeforeTheEndpoint() throws Exception {
        mvc.perform(post(TxnTokens.TOKEN_PATH).with(x509(certificate("gateway"))).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("client_id", "gateway"))
                .andExpect(status().isForbidden());
        mvc.perform(post(TxnTokens.TOKEN_PATH).contentType(MediaType.APPLICATION_FORM_URLENCODED).param("client_id", "ai"))
                .andExpect(status().isForbidden());
        mvc.perform(get(TxnTokens.JWKS_PATH).with(x509(certificate("gateway")))).andExpect(status().isForbidden());

        assertThat(tokens.find("fleet.tts.tokens").counters()).as("端点一次也没被调用").allSatisfy(counter ->
                assertThat(counter.count()).isZero());
    }

    @Test
    void endpointsNeedNoAccessToken() throws Exception {
        mvc.perform(post(TxnTokens.TOKEN_PATH).with(x509(certificate("ai"))).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("grant_type", TxnTokens.GRANT_TYPE))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("invalid_client"))
                .andExpect(jsonPath("$.error_description").value("missing_client_id"))
                .andExpect(header().doesNotExist(HttpHeaders.WWW_AUTHENTICATE));

        Counter counter = tokens.find("fleet.tts.tokens").tags("result", "denied", "reason", "missing_client_id").counter();
        assertThat(counter).isNotNull();
        assertThat(counter.count()).isEqualTo(1);
    }

    private static X509Certificate certificate(String service) {
        return PKI.issue(service, Duration.ofHours(1)).chain().getFirst();
    }

    @Configuration(proxyBeanMethods = false)
    @Import(ResourceServerTestConfiguration.class)
    @ImportAutoConfiguration({
            org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration.class,
            org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration.class,
            org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration.class,
            org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration.class,
            org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration.class,
            org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration.class,
            FleetHttpPeerIdentityAutoConfiguration.class
    })
    static class Config {

        /**
         * 第二期的 HTTP 策略，按上面的属性绑定，启动模式 strict。
         *
         * @param environment 环境
         * @return 策略
         */
        @Bean
        HttpAccessPolicy httpAccessPolicy(Environment environment) {
            return new HttpAccessPolicy(new HttpSecurityPolicySource(HttpSecurityPolicy.bind(environment), SecurityMode.STRICT));
        }

        @Bean
        SimpleMeterRegistry tokens() {
            return new SimpleMeterRegistry();
        }

        /**
         * 令牌端点；主体令牌、业务上下文与签名都不会用到（请求在调用方认证就停下）。
         *
         * @param tokens 计数
         * @return 端点
         */
        @Bean
        TokenExchangeController tokenExchangeController(SimpleMeterRegistry tokens) {
            AuthSecurityContextResolver securityContext = mock(AuthSecurityContextResolver.class, invocation -> {
                throw new IllegalStateException("请求在调用方认证就停下，不加载业务上下文");
            });
            MutableClock clock = new MutableClock(Instant.parse("2026-12-08T00:00:00Z"));
            FakeTransit transit = new FakeTransit(clock);
            TtsProperties properties = TtsTestRegistry.properties();
            TxnTokenIssuer issuer = new TxnTokenIssuer(new TxnSigningKeys(transit, properties, clock, new SimpleMeterRegistry()),
                    new TransitJwsSigner(transit, "fleet-txn-token"), properties, TtsTestRegistry.TRUST_DOMAIN, clock);
            SubjectTokenValidator subjectTokens = new SubjectTokenValidator(properties, null, "https://keycloak.invalid/realms/github-dev",
                    new FleetOAuth2Properties.JwkSet());
            return new TokenExchangeController(properties, subjectTokens, securityContext, issuer, TtsTestRegistry.TRUST_DOMAIN, tokens);
        }
    }
}
