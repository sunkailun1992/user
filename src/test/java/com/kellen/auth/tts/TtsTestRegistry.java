package com.kellen.auth.tts;

import java.util.List;

/**
 * 测试用的令牌服务配置：申请方登记表照 user-spring.yaml 的目标形态取其中几项（计划 Global Constraints）。
 *
 * @author 孙凯伦
 */
final class TtsTestRegistry {

    static final String TRUST_DOMAIN = "github-dev";

    private TtsTestRegistry() {
    }

    /**
     * @return 登记了 ai、ai-agent、mcp、rag 的配置；dev-tools 不登记
     */
    static TtsProperties properties() {
        TtsProperties properties = new TtsProperties();
        properties.getRequesters().put("ai", requester("github-api", "fleet.rpc"));
        properties.getRequesters().put("ai-agent", requester("github-ai-agent", "fleet.rpc"));
        properties.getRequesters().put("mcp", requester("github-mcp", "fleet.context"));
        properties.getRequesters().put("rag", requester("github-api", "fleet.context"));
        return properties;
    }

    private static TtsProperties.Requester requester(String audience, String scope) {
        TtsProperties.Requester requester = new TtsProperties.Requester();
        requester.setAudiences(List.of(audience));
        requester.setScopes(List.of(scope));
        return requester;
    }
}
