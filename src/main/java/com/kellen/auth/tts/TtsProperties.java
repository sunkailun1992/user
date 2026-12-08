package com.kellen.auth.tts;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 令牌服务配置（前缀 {@code fleet.security.tts}，Nacos 的 user-spring.yaml）：令牌寿命、登录 OpenBao 的角色、签名钥与调用方登记表。
 *
 * @author 孙凯伦
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "fleet.security.tts")
public class TtsProperties {

    /**
     * 事务令牌的寿命（设计第三期第 2 节：300 秒）；也是换钥后旧版本在公钥集合里多留的时长。
     */
    private Duration tokenLifetime = Duration.ofSeconds(300);

    /**
     * 以证书认证登录 OpenBao 的角色：只许用签名钥签名、读它的公钥。
     */
    private String openbaoRole = "user-tts";

    /**
     * 签名钥。
     */
    private SigningKey signingKey = new SigningKey();

    /**
     * 调用方登记表（RFC 8705 第 2.1 节的 {@code tls_client_auth}）：键是 {@code client_id}，即调用方的服务名。
     */
    private Map<String, Requester> requesters = new LinkedHashMap<>();

    /**
     * 创建带缺省值的配置，由 Spring Boot 按前缀绑定。
     */
    public TtsProperties() {
    }

    /**
     * 签名钥：OpenBao Transit 里的 {@code ecdsa-p256} 钥，不可导出，版本由 OpenBao 按周期自动加一。
     */
    @Getter
    @Setter
    public static class SigningKey {

        /**
         * Transit 钥名；公钥集合与令牌头部的 {@code kid} 是 {@code <钥名>.v<版本>}。
         */
        private String name = "fleet-txn-token";

        /**
         * 新版本先发布进公钥集合、过这么久才用它签名（OIDC Core 第 10.1.1 节），让各服务缓存的公钥集合先换上新版本。
         */
        private Duration publishLead = Duration.ofMinutes(10);

        /**
         * 创建带缺省值的配置。
         */
        public SigningKey() {
        }
    }

    /**
     * 一个调用方可以申请的受众与范围。
     */
    @Getter
    @Setter
    public static class Requester {

        /**
         * 可以拿来换令牌的访问令牌受众（与该服务资源服务器的 {@code audiences} 一致）。
         */
        private List<String> audiences = new ArrayList<>();

        /**
         * 可以申请的范围：{@code fleet.rpc} 或 {@code fleet.context}。
         */
        private List<String> scopes = new ArrayList<>();

        /**
         * 创建空的登记项。
         */
        public Requester() {
        }
    }
}
