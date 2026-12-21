package com.kellen.auth.keycloak;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Keycloak 账号同步配置（前缀 {@code fleet.keycloak.admin}，Nacos 的 user-spring.yaml）。
 *
 * @author 孙凯伦
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "fleet.keycloak.admin")
public class KeycloakAdminProperties {

    private static final String PREFIX = "fleet.keycloak.admin.";

    /**
     * 签发方（https://&lt;主机&gt;/realms/&lt;域&gt;）；管理接口地址由它推出。
     */
    private String issuerUri;

    /**
     * 取管理令牌的客户端注册 ID（spring.security.oauth2.client.registration 下的客户端凭证注册）。
     */
    private String clientRegistrationId = "keycloak-admin";

    /**
     * 连接管理接口的超时，缺省 2 秒。改了重启 user 生效。
     */
    private Duration connectTimeout = Duration.ofSeconds(2);

    /**
     * 一次管理接口请求从发出到读完应答的时限，缺省 5 秒；Keycloak 卡住时账号同步到点按“同步到 Keycloak 失败”报错。改了重启 user 生效。
     */
    private Duration readTimeout = Duration.ofSeconds(5);

    /**
     * 创建带缺省值的配置，由 Spring Boot 按前缀绑定。
     */
    public KeycloakAdminProperties() {
    }

    /**
     * 设连接管理接口的超时；必须大于 0，否则启动失败。
     *
     * @param connectTimeout 连接超时
     */
    public void setConnectTimeout(Duration connectTimeout) {
        this.connectTimeout = requirePositive(connectTimeout, "connect-timeout");
    }

    /**
     * 设一次管理接口请求的时限；必须大于 0，否则启动失败：写 0 在 JDK 客户端里等于不限时，负数让每个请求立刻失败。
     *
     * @param readTimeout 读超时
     */
    public void setReadTimeout(Duration readTimeout) {
        this.readTimeout = requirePositive(readTimeout, "read-timeout");
    }

    /**
     * 管理接口地址：签发方的 {@code /realms/<域>} 换成 {@code /admin/realms/<域>}（Keycloak 的固定格式）。
     *
     * @return 管理接口地址
     */
    public String adminBaseUrl() {
        if (issuerUri == null || !issuerUri.contains("/realms/")) {
            throw new IllegalStateException("fleet.keycloak.admin.issuer-uri 必须是 Keycloak 域地址（…/realms/<域>）");
        }
        return issuerUri.replace("/realms/", "/admin/realms/");
    }

    /** 时长要大于 0；不合法时消息里只写键名。 */
    private static Duration requirePositive(Duration value, String key) {
        if (value == null || value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(PREFIX + key + " 必须大于 0");
        }
        return value;
    }
}
