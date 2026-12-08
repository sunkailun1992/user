package com.kellen.auth.tts;

import com.kellen.security.SecurityUser;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.identity.openbao.TransitUnavailableException;
import com.kellen.security.txn.TxnTokens;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 签发事务令牌（draft-ietf-oauth-transaction-tokens-11；格式见设计第三期第 2 节）。头部 {@code typ} 为 {@value TxnTokens#TYPE}、
 * {@code alg} 为 ES256、{@code kid} 为此刻启用的签名钥版本；载荷只有 {@code iss}、{@code aud}、{@code iat}、{@code exp}、
 * {@value TxnTokens#TXN}、{@code sub}、{@value TxnTokens#SCOPE}、{@value TxnTokens#REQUESTING_WORKLOAD}、
 * {@value TxnTokens#TRANSACTION_CONTEXT}（租户、Keycloak 用户 ID）与 {@value TxnTokens#REQUEST_CONTEXT}（来源地址、认证方式、传输方式），
 * 不放权限码、角色、数据范围，也不放访问令牌。签名经 OpenBao Transit，私钥不出 OpenBao。
 *
 * @author 孙凯伦
 */
public class TxnTokenIssuer {

    /** {@value TxnTokens#REQUEST_CONTEXT} 里的认证方式：主体令牌是 Keycloak 签的访问令牌（计划取舍 20）。 */
    static final String AUTHN = "keycloak";

    private final TxnSigningKeys keys;

    private final TransitJwsSigner signer;

    private final Duration lifetime;

    private final String trustDomain;

    private final String issuer;

    private final Clock clock;

    /**
     * @param keys        签名钥的轮换阶段
     * @param signer      经 Transit 签名的签名器
     * @param properties  令牌服务配置：令牌寿命
     * @param trustDomain 信任域：令牌的受众，签发方与申请方的 SPIFFE ID 都在其中
     * @param clock       时钟
     */
    public TxnTokenIssuer(TxnSigningKeys keys, TransitJwsSigner signer, TtsProperties properties, String trustDomain, Clock clock) {
        this.keys = Objects.requireNonNull(keys, "keys");
        this.signer = Objects.requireNonNull(signer, "signer");
        this.lifetime = properties.getTokenLifetime();
        this.trustDomain = Objects.requireNonNull(trustDomain, "trustDomain");
        this.issuer = TxnTokens.issuer(trustDomain);
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * @param user      业务上下文规则给出的用户：用户 ID、此次的租户、Keycloak 用户 ID
     * @param requester 已认证的申请方服务名
     * @param scope     签发的范围（空格分隔）
     * @param clientIp  原请求的来源地址，可为 {@code null}，只作记录
     * @param transport 原请求的传输方式，可为 {@code null}
     * @return 签好的令牌、有效秒数与事务 ID
     * @throws TransitUnavailableException 读不到签名钥，或 Transit 签不了
     */
    public IssuedTxnToken issue(SecurityUser user, String requester, String scope, String clientIp, String transport) {
        TxnSigningKeys.ActiveKey key = keys.active();
        Instant issuedAt = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        String txn = UUID.randomUUID().toString();
        Map<String, Object> transactionContext = new LinkedHashMap<>();
        transactionContext.put(TxnTokens.TENANT_ID, user.getTenantId());
        transactionContext.put(TxnTokens.IDP_SUBJECT, user.getIdpSubject());
        Map<String, Object> requestContext = new LinkedHashMap<>();
        if (clientIp != null) {
            requestContext.put(TxnTokens.REQUEST_IP, clientIp);
        }
        requestContext.put(TxnTokens.AUTHN, AUTHN);
        if (transport != null) {
            requestContext.put(TxnTokens.TRANSPORT, transport);
        }
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer(issuer)
                .audience(trustDomain)
                .issueTime(Date.from(issuedAt))
                .expirationTime(Date.from(issuedAt.plus(lifetime)))
                .claim(TxnTokens.TXN, txn)
                .subject(user.getUserId())
                .claim(TxnTokens.SCOPE, scope)
                .claim(TxnTokens.REQUESTING_WORKLOAD, SpiffeId.forService(trustDomain, requester).toString())
                .claim(TxnTokens.TRANSACTION_CONTEXT, transactionContext)
                .claim(TxnTokens.REQUEST_CONTEXT, requestContext)
                .build();
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).type(new JOSEObjectType(TxnTokens.TYPE))
                .keyID(key.kid()).build(), claims);
        try {
            jwt.sign(signer);
        } catch (JOSEException e) {
            // Nimbus 把签名器抛的运行时异常包成 JOSEException（起因保留）：Transit 不可用照原样抛出，端点回 503。
            if (e.getCause() instanceof TransitUnavailableException unavailable) {
                throw unavailable;
            }
            throw new IllegalStateException("签发事务令牌失败", e);
        }
        return new IssuedTxnToken(jwt.serialize(), lifetime.toSeconds(), txn);
    }

    /**
     * 签好的事务令牌。
     *
     * @param token     紧凑序列化的令牌
     * @param expiresIn 有效秒数（RFC 6749 的 {@code expires_in}）
     * @param txn       事务 ID，日志只记它
     */
    public record IssuedTxnToken(String token, long expiresIn, String txn) {
    }
}
