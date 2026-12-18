package com.kellen.auth.tts;

import com.kellen.security.oauth2.FleetIssuedAtValidator;
import com.kellen.security.oauth2.FleetOAuth2Properties;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.HttpClientSettings;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtDecoderInitializationException;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.SupplierJwtDecoder;
import org.springframework.web.client.RestOperations;
import org.springframework.web.client.RestTemplate;

import java.util.List;
import java.util.Objects;

/**
 * 校验主体令牌（RFC 8693 的 {@code subject_token}：用户的 Keycloak 访问令牌）。按计划取舍 22 另建一个解码器：签发方与公钥集合同 user
 * 的资源服务器，只收 RS256；有效期与签发方照 Spring Security 的缺省校验，签发时间照资源服务器的 {@link FleetIssuedAtValidator}。
 * 受众不用资源服务器的 {@code github-api}，按申请方登记的受众核对（令牌的受众至少有一个在登记里）；必须带业务用户 ID
 * （{@value #USER_ID}，非空字符串）。
 *
 * <p>只配了签发方时与 Spring Boot 的资源服务器相同：第一次用到才按 OIDC 发现文档取公钥集合的地址，构造时不联网，取不到下次再试。
 * 取发现文档与公钥集合同 utils 的资源服务器按 {@code fleet.security.oauth2.jwk-set.*} 限时（缺省连接 2 秒、整次请求 5 秒），用 JDK
 * 自带的客户端：读超时管整次请求，Keycloak 卡住或一点一点吐字节都在时限内断开，按下面的“暂时取不到”处理。</p>
 *
 * <p>失败分两类：令牌本身不合格抛 {@link TtsDeniedException}（{@code invalid_request}，原因 {@value #BAD_SUBJECT_TOKEN}、
 * {@value #WRONG_AUDIENCE} 或 {@value #NO_USER}）；签发方的元数据或公钥集合暂时取不到抛 {@link JwtException}（不是
 * {@link BadJwtException}，同 Spring Security 资源服务器的分法），令牌端点按暂不可用回 503。异常消息不带令牌。</p>
 *
 * @author 孙凯伦
 */
public class SubjectTokenValidator {

    /** 访问令牌里业务用户 ID 的声明名（同 utils 资源服务器的缺省）。 */
    static final String USER_ID = "user_id";

    /** 原因码：令牌无效、过期、签发方或算法不对。 */
    static final String BAD_SUBJECT_TOKEN = "bad_subject_token";

    /** 原因码：令牌的受众不在申请方的登记里。 */
    static final String WRONG_AUDIENCE = "wrong_audience";

    /** 原因码：令牌不带业务用户 ID（机器令牌）。 */
    static final String NO_USER = "no_user";

    private final TtsProperties properties;

    private final JwtDecoder decoder;

    /**
     * @param properties 令牌服务配置：申请方登记的受众
     * @param jwkSetUri  公钥集合地址；空时按签发方的 OIDC 发现文档取（同 user 的资源服务器）
     * @param issuer     签发方（同 user 资源服务器的 {@code issuer-uri}）
     * @param timeouts   取发现文档与公钥集合的超时（同 user 资源服务器的 {@code fleet.security.oauth2.jwk-set.*}）
     */
    public SubjectTokenValidator(TtsProperties properties, String jwkSetUri, String issuer, FleetOAuth2Properties.JwkSet timeouts) {
        this.properties = Objects.requireNonNull(properties, "properties");
        if (issuer == null || issuer.isBlank()) {
            throw new IllegalArgumentException("主体令牌的签发方未配置");
        }
        OAuth2TokenValidator<Jwt> validator = new DelegatingOAuth2TokenValidator<>(JwtValidators.createDefaultWithIssuer(issuer),
                new FleetIssuedAtValidator());
        RestOperations keySetClient = keySetClient(Objects.requireNonNull(timeouts, "timeouts"));
        this.decoder = jwkSetUri == null || jwkSetUri.isBlank()
                ? new SupplierJwtDecoder(() -> rs256(NimbusJwtDecoder.withIssuerLocation(issuer), keySetClient, validator))
                : rs256(NimbusJwtDecoder.withJwkSetUri(jwkSetUri), keySetClient, validator);
    }

    /**
     * @param subjectToken 主体令牌
     * @param requester    已认证的申请方服务名
     * @return 验过的访问令牌
     * @throws TtsDeniedException 令牌不合格
     * @throws JwtException       签发方的元数据或公钥集合暂时取不到
     */
    public Jwt validate(String subjectToken, String requester) {
        Jwt jwt = decode(subjectToken);
        TtsProperties.Requester registration = properties.getRequesters().get(requester);
        List<String> audiences = jwt.getAudience();
        if (registration == null || audiences == null || audiences.stream().noneMatch(registration.getAudiences()::contains)) {
            throw TtsDeniedException.invalidRequest(WRONG_AUDIENCE);
        }
        if (!(jwt.getClaims().get(USER_ID) instanceof String userId) || userId.isBlank()) {
            throw TtsDeniedException.invalidRequest(NO_USER);
        }
        return jwt;
    }

    private Jwt decode(String subjectToken) {
        try {
            return decoder.decode(subjectToken);
        } catch (BadJwtException e) {
            throw TtsDeniedException.invalidRequest(BAD_SUBJECT_TOKEN);
        } catch (JwtDecoderInitializationException e) {
            throw new JwtException("签发方的元数据暂时取不到", e);
        }
    }

    private static JwtDecoder rs256(NimbusJwtDecoder.JwkSetUriJwtDecoderBuilder builder, RestOperations keySetClient,
                                    OAuth2TokenValidator<Jwt> validator) {
        NimbusJwtDecoder decoder = builder.restOperations(keySetClient).jwsAlgorithm(SignatureAlgorithm.RS256).build();
        decoder.setJwtValidator(validator);
        return decoder;
    }

    /**
     * 取发现文档与公钥集合的客户端，与 utils 资源服务器的相同：JDK 自带的客户端，连接与整次请求按配置限时。库缺省的客户端连接、读各
     * 30 秒，按每次读计时，挡不住一点一点吐字节的接口。
     */
    private static RestOperations keySetClient(FleetOAuth2Properties.JwkSet timeouts) {
        HttpClientSettings settings = HttpClientSettings.defaults().withTimeouts(timeouts.getConnectTimeout(), timeouts.getReadTimeout());
        return new RestTemplate(ClientHttpRequestFactoryBuilder.jdk().build(settings));
    }
}
