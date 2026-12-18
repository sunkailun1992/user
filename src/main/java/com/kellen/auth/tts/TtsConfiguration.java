package com.kellen.auth.tts;

import com.kellen.security.identity.FleetWorkloadIdentityAutoConfiguration;
import com.kellen.security.identity.IdentityProperties;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.identity.WorkloadIdentitySource;
import com.kellen.security.identity.openbao.OpenBaoTransit;
import com.kellen.security.identity.openbao.TransitOperations;
import com.kellen.security.identity.openbao.TransitUnavailableException;
import com.kellen.security.oauth2.FleetOAuth2Properties;
import com.kellen.security.txn.FleetTxnTokenAutoConfiguration;
import com.kellen.security.txn.SignedContextCodec;
import com.nimbusds.jose.KeySourceException;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import io.micrometer.core.instrument.Metrics;
import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.SpringBootCondition;
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.OAuth2ResourceServerProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

import java.time.Clock;

/**
 * 令牌服务（服务身份第三期）：登录 OpenBao 的 Transit 客户端、签名钥的轮换阶段、经 Transit 签名的签名器、本服务自己验签用的本地
 * 公钥集合（bean 名 {@value FleetTxnTokenAutoConfiguration#JWK_SOURCE}：utils 的自动配置见到同名 bean 就不再建经内部 HTTP 取的远程
 * 公钥集合），以及令牌端点用的主体令牌校验与事务令牌签发（端点 {@link TokenExchangeController}、公钥集合 {@link TxnJwksController}
 * 与本类同一个生效条件）。
 *
 * <p>只在服务身份开启时建：登录 OpenBao 要出示服务证书，令牌端点要核对 mTLS 对端身份。都是 off 时 user 照常启动，这些都不建。</p>
 *
 * @author 孙凯伦
 */
@Configuration(proxyBeanMethods = false)
@Conditional(TtsConfiguration.OnServiceIdentity.class)
@EnableConfigurationProperties(TtsProperties.class)
public class TtsConfiguration {

    /**
     * 以证书认证登录 {@code fleet.security.tts.openbao-role} 的 Transit 客户端；登录失败只记 WARN，用到时再登录。
     *
     * @param identity   服务身份配置：OpenBao 地址与 Transit 挂载点
     * @param source     身份来源
     * @param properties 令牌服务配置
     * @return Transit 客户端，容器关闭时关
     */
    @Bean(destroyMethod = "close")
    public TransitOperations txnSigningTransit(IdentityProperties identity, WorkloadIdentitySource source, TtsProperties properties) {
        return OpenBaoTransit.login(identity, source, properties.getOpenbaoRole(), Metrics.globalRegistry);
    }

    /**
     * @param txnSigningTransit Transit 客户端
     * @param properties        令牌服务配置
     * @return 签名钥的轮换阶段
     */
    @Bean
    public TxnSigningKeys txnSigningKeys(TransitOperations txnSigningTransit, TtsProperties properties) {
        return new TxnSigningKeys(txnSigningTransit, properties, Clock.systemUTC());
    }

    /**
     * @param txnSigningTransit Transit 客户端
     * @param properties        令牌服务配置
     * @return 经 Transit 签 ES256 的签名器
     */
    @Bean
    public TransitJwsSigner transitJwsSigner(TransitOperations txnSigningTransit, TtsProperties properties) {
        return new TransitJwsSigner(txnSigningTransit, properties.getSigningKey().getName());
    }

    /**
     * 主体令牌的校验：签发方、公钥集合与取它们的超时同 user 的资源服务器（只配签发方时第一次用到才发现，构造时不联网），受众按申请方
     * 登记核对。
     *
     * @param properties     令牌服务配置
     * @param resourceServer Spring Boot 资源服务器配置：{@code issuer-uri}、{@code jwk-set-uri}
     * @param fleet          utils 的 OAuth2 配置：取发现文档与公钥集合的超时 {@code fleet.security.oauth2.jwk-set.*}
     * @return 主体令牌的校验
     */
    @Bean
    public SubjectTokenValidator subjectTokenValidator(TtsProperties properties, OAuth2ResourceServerProperties resourceServer,
                                                       FleetOAuth2Properties fleet) {
        return new SubjectTokenValidator(properties, resourceServer.getJwt().getJwkSetUri(), resourceServer.getJwt().getIssuerUri(),
                fleet.getJwkSet());
    }

    /**
     * @param txnSigningKeys   签名钥的轮换阶段
     * @param transitJwsSigner 经 Transit 签名的签名器
     * @param properties       令牌服务配置：令牌寿命
     * @param environment      环境：信任域
     * @return 事务令牌的签发
     */
    @Bean
    public TxnTokenIssuer txnTokenIssuer(TxnSigningKeys txnSigningKeys, TransitJwsSigner transitJwsSigner, TtsProperties properties,
                                         Environment environment) {
        return new TxnTokenIssuer(txnSigningKeys, transitJwsSigner, properties,
                environment.getRequiredProperty(FleetWorkloadIdentityAutoConfiguration.TRUST_DOMAIN), Clock.systemUTC());
    }

    /**
     * 业务上下文的签名器：签名的业务上下文接口与本服务的业务上下文来源共用，与事务令牌同一把签名钥。编码器由 utils 在有
     * {@value FleetTxnTokenAutoConfiguration#JWK_SOURCE} 时建（就是下面的公钥集合）。
     *
     * @param txnSigningKeys   签名钥的轮换阶段
     * @param transitJwsSigner 经 Transit 签名的签名器
     * @param codec            业务上下文的编码
     * @return 业务上下文的签名器
     */
    @Bean
    public SecurityContextSigner securityContextSigner(TxnSigningKeys txnSigningKeys, TransitJwsSigner transitJwsSigner,
                                                       SignedContextCodec codec) {
        return new SecurityContextSigner(txnSigningKeys, transitJwsSigner, codec, Clock.systemUTC());
    }

    /**
     * 本服务验签用的公钥集合：直接取此刻发布的，不走网络。读不到 Transit 时按 {@link JWKSource} 的约定报
     * {@link KeySourceException}，验证方记 {@code keys_unavailable}。
     *
     * @param txnSigningKeys 签名钥的轮换阶段
     * @return 公钥来源
     */
    @Bean(FleetTxnTokenAutoConfiguration.JWK_SOURCE)
    public JWKSource<SecurityContext> txnJwkSource(TxnSigningKeys txnSigningKeys) {
        return (selector, context) -> {
            try {
                return selector.select(txnSigningKeys.published());
            } catch (TransitUnavailableException e) {
                throw new KeySourceException("读不到 Transit 的签名钥", e);
            }
        };
    }

    /**
     * 服务身份开启：本 JVM 记下的启动模式里有一条链路不是 off，与 {@code FleetWorkloadIdentityAutoConfiguration} 的条件相同。
     * 不用 {@code @ConditionalOnBean(WorkloadIdentitySource.class)}：本类是应用自己的配置，先于自动配置处理，那时身份来源还没登记。
     */
    static final class OnServiceIdentity extends SpringBootCondition {

        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return SecurityStartupModes.anyNotOff() ? ConditionOutcome.match("服务身份已开启")
                    : ConditionOutcome.noMatch("启动模式都是 off，没有服务身份");
        }
    }
}
