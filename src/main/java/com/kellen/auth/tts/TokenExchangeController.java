package com.kellen.auth.tts;

import com.kellen.security.SecurityUser;
import com.kellen.security.http.servlet.HttpCallerIdentity;
import com.kellen.security.identity.FleetWorkloadIdentityAutoConfiguration;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.identity.openbao.TransitUnavailableException;
import com.kellen.security.oauth2.SecurityContextResult;
import com.kellen.security.oauth2.SecurityContextRpcService;
import com.kellen.security.txn.TxnTokens;
import com.kellen.utils.json.JsonUtil;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 令牌端点：{@code POST /internal/tts/token}，表单编码（draft-ietf-oauth-transaction-tokens-11 第 11 节、RFC 8693）。申请方拿用户的
 * 访问令牌换事务令牌。只在内部 mTLS 端口上提供、不要访问令牌（计划取舍 21），调用方先由 HTTP 策略的路由 {@code user-tts} 限定。
 *
 * <p>按顺序处理，任何一步不过就停：</p>
 * <ol>
 *   <li>请求本身：参数只能放在表单里、每个至多一次（RFC 6749 第 3.2 节），否则 400 {@code invalid_request}；</li>
 *   <li>调用方认证（RFC 8705 第 2.1 节 {@code tls_client_auth}，计划取舍 5）：{@code client_id} 必填、在登记表里，且
 *       {@code spiffe://<信任域>/<client_id>} 等于 TLS 握手取得的对端身份，否则 401 {@code invalid_client}；</li>
 *   <li>请求格式：{@code grant_type}、{@code requested_token_type}、{@code subject_token_type}（只收访问令牌，自签与不签名的缺省拒绝）、
 *       {@code subject_token}、{@code audience}（本信任域）、{@code scope}（能解析、不为空）、{@code request_details}、
 *       {@code request_context}；</li>
 *   <li>主体令牌：交给 {@link SubjectTokenValidator}；</li>
 *   <li>业务上下文规则（user 的 {@code resolve}）：用户存在且启用，请求的租户可访问（没给就用缺省租户），登记的 Keycloak 用户 ID
 *       等于令牌的 {@code sub}；</li>
 *   <li>范围不超过申请方的登记（{@value TxnTokens#SCOPE_RPC} 包含 {@value TxnTokens#SCOPE_CONTEXT}），否则 400 {@code invalid_scope}；</li>
 *   <li>签发。</li>
 * </ol>
 *
 * <p>错误照计划取舍 6：响应体只有 {@code error} 与 {@code error_description}（ASCII 原因码，不带用户数据）。读不到 Transit 或签发方
 * 暂时取不到时回 503，不带响应体。所有响应都带 {@code Cache-Control: no-store}、{@code Pragma: no-cache}。每个响应计一次
 * {@value #METRIC}：{@code requester} 只取认证过的申请方（没认证过记 {@value #UNAUTHENTICATED}），{@code result} 为
 * {@code issued}、{@code denied} 或 {@code unavailable}，{@code reason} 为原因码（签发成功记 {@value #NONE}）。日志不记令牌。</p>
 *
 * @author 孙凯伦
 */
@RestController
@Conditional(TtsConfiguration.OnServiceIdentity.class)
public class TokenExchangeController {

    /** 计数器：每个响应计一次。 */
    static final String METRIC = "fleet.tts.tokens";

    /** 没认证过的申请方在计数器里的标签值。 */
    static final String UNAUTHENTICATED = "unknown";

    /** 签发成功时计数器的原因。 */
    static final String NONE = "-";

    private static final Logger log = LoggerFactory.getLogger(TokenExchangeController.class);

    /** 申请方能要的范围。 */
    private static final Set<String> SCOPES = Set.of(TxnTokens.SCOPE_RPC, TxnTokens.SCOPE_CONTEXT);

    /** {@code request_context} 里记录的值：可打印 ASCII，不含空格，至多 64 个字符。 */
    private static final Pattern CONTEXT_VALUE = Pattern.compile("[\\x21-\\x7E]{1,64}");

    private final TtsProperties properties;

    private final SubjectTokenValidator subjectTokens;

    private final SecurityContextRpcService securityContext;

    private final TxnTokenIssuer issuer;

    private final String trustDomain;

    private final MeterRegistry registry;

    /**
     * 计数器注册到 {@link Metrics#globalRegistry}（同签名钥的仪表）。
     *
     * @param properties      令牌服务配置：申请方登记表
     * @param subjectTokens   主体令牌的校验
     * @param securityContext 业务上下文规则（user 的 {@code resolve}）
     * @param issuer          事务令牌的签发
     * @param trustDomain     信任域
     */
    @Autowired
    public TokenExchangeController(TtsProperties properties, SubjectTokenValidator subjectTokens,
                                   SecurityContextRpcService securityContext, TxnTokenIssuer issuer,
                                   @Value("${" + FleetWorkloadIdentityAutoConfiguration.TRUST_DOMAIN + "}") String trustDomain) {
        this(properties, subjectTokens, securityContext, issuer, trustDomain, Metrics.globalRegistry);
    }

    /**
     * @param properties      令牌服务配置：申请方登记表
     * @param subjectTokens   主体令牌的校验
     * @param securityContext 业务上下文规则（user 的 {@code resolve}）
     * @param issuer          事务令牌的签发
     * @param trustDomain     信任域
     * @param registry        计数器注册到这里
     */
    public TokenExchangeController(TtsProperties properties, SubjectTokenValidator subjectTokens,
                                   SecurityContextRpcService securityContext, TxnTokenIssuer issuer, String trustDomain,
                                   MeterRegistry registry) {
        this.properties = Objects.requireNonNull(properties, "properties");
        this.subjectTokens = Objects.requireNonNull(subjectTokens, "subjectTokens");
        this.securityContext = Objects.requireNonNull(securityContext, "securityContext");
        this.issuer = Objects.requireNonNull(issuer, "issuer");
        this.trustDomain = Objects.requireNonNull(trustDomain, "trustDomain");
        this.registry = Objects.requireNonNull(registry, "registry");
    }

    /**
     * @param request 表单编码的令牌交换请求
     * @return 200 事务令牌；400、401 拒绝；503 暂不可用
     */
    @PostMapping(TxnTokens.TOKEN_PATH)
    public ResponseEntity<Map<String, Object>> token(HttpServletRequest request) {
        String requester = UNAUTHENTICATED;
        try {
            Map<String, String> form = form(request);
            requester = authenticate(form, request);
            TokenRequest token = parse(form);
            Jwt subject = subjectTokens.validate(token.subjectToken(), requester);
            SecurityUser user = resolve(subject, token.tenantId());
            requireRegistered(requester, token.scopes());
            String scope = String.join(" ", token.scopes());
            TxnTokenIssuer.IssuedTxnToken issued = issuer.issue(user, requester, scope, token.clientIp(), token.transport());
            count(requester, "issued", NONE);
            log.debug("签发事务令牌：申请方 {}，txn {}", requester, issued.txn());
            return issued(issued, scope, token.requestedScope());
        } catch (TtsDeniedException e) {
            count(requester, "denied", e.reason());
            if (TtsDeniedException.INVALID_CLIENT.equals(e.error())) {
                log.warn("令牌端点的调用方认证不过：{}（对端 {}）", e.reason(),
                        HttpCallerIdentity.of(request).map(SpiffeId::toString).orElse("没有客户端证书"));
            } else {
                log.debug("拒绝签发事务令牌：申请方 {}，{}（{}）", requester, e.error(), e.reason());
            }
            return denied(e);
        } catch (TransitUnavailableException e) {
            return unavailable(requester, "transit_unavailable", e);
        } catch (JwtException e) {
            // 主体令牌本身不合格已在校验里转成拒绝；到这里的是签发方的元数据或公钥集合暂时取不到。
            return unavailable(requester, "issuer_unavailable", e);
        }
    }

    /** 参数只取表单（不收查询串），每个至多一次；没有值的按没给处理（RFC 6749 第 3.2 节）。 */
    private static Map<String, String> form(HttpServletRequest request) {
        if (request.getQueryString() != null && !request.getQueryString().isEmpty()) {
            throw TtsDeniedException.invalidRequest("parameters_in_query");
        }
        Map<String, String> form = new HashMap<>();
        request.getParameterMap().forEach((name, values) -> {
            if (values.length > 1) {
                throw TtsDeniedException.invalidRequest("duplicate_parameter");
            }
            if (values.length == 1 && !values[0].isEmpty()) {
                form.put(name, values[0]);
            }
        });
        return form;
    }

    /** RFC 8705 第 2.1 节 {@code tls_client_auth}：返回认证过的申请方服务名。 */
    private String authenticate(Map<String, String> form, HttpServletRequest request) {
        String clientId = form.get("client_id");
        if (clientId == null) {
            throw TtsDeniedException.invalidClient("missing_client_id");
        }
        if (!properties.getRequesters().containsKey(clientId)) {
            throw TtsDeniedException.invalidClient("unregistered_client");
        }
        SpiffeId peer = HttpCallerIdentity.of(request).orElseThrow(() -> TtsDeniedException.invalidClient("no_client_certificate"));
        if (!peer.equals(SpiffeId.forService(trustDomain, clientId))) {
            throw TtsDeniedException.invalidClient("client_mismatch");
        }
        return clientId;
    }

    private TokenRequest parse(Map<String, String> form) {
        if (!TxnTokens.GRANT_TYPE.equals(required(form, "grant_type"))) {
            throw new TtsDeniedException(TtsDeniedException.UNSUPPORTED_GRANT_TYPE, "grant_type_not_supported");
        }
        if (!TxnTokens.TOKEN_TYPE.equals(required(form, "requested_token_type"))) {
            throw TtsDeniedException.invalidRequest("bad_requested_token_type");
        }
        if (!TxnTokens.ACCESS_TOKEN_TYPE.equals(required(form, "subject_token_type"))) {
            // 自签（self_signed）与不签名（unsigned_json）的主体令牌是服务内部发起的请求用的，缺省不收（草案第 7.3 节）。
            throw TtsDeniedException.invalidRequest("subject_type_not_allowed");
        }
        String subjectToken = required(form, "subject_token");
        if (!trustDomain.equals(required(form, "audience"))) {
            throw new TtsDeniedException(TtsDeniedException.INVALID_TARGET, "audience_not_trust_domain");
        }
        String requestedScope = form.get("scope");
        Set<String> scopes = scopes(requestedScope);
        String tenantId = tenantId(form.get("request_details"));
        JsonNode context = jsonObject(form.get("request_context"), "bad_request_context");
        return new TokenRequest(subjectToken, requestedScope, scopes, tenantId, contextValue(context, TxnTokens.REQUEST_IP),
                contextValue(context, TxnTokens.TRANSPORT));
    }

    private static String required(Map<String, String> form, String name) {
        String value = form.get(name);
        if (value == null) {
            throw TtsDeniedException.invalidRequest("missing_" + name);
        }
        return value;
    }

    /** 空格分隔（RFC 6749 第 3.3 节），去掉重复，只认 {@link #SCOPES}。 */
    private static Set<String> scopes(String scope) {
        Set<String> scopes = new LinkedHashSet<>();
        if (scope != null) {
            for (String value : scope.split(" ")) {
                if (!value.isEmpty()) {
                    scopes.add(value);
                }
            }
        }
        if (scopes.isEmpty()) {
            throw new TtsDeniedException(TtsDeniedException.INVALID_SCOPE, "missing_scope");
        }
        if (!SCOPES.containsAll(scopes)) {
            throw new TtsDeniedException(TtsDeniedException.INVALID_SCOPE, "unknown_scope");
        }
        return scopes;
    }

    /** {@code request_details} 的 {@value TxnTokens#TENANT_ID}：没给或为 {@code null} 时用用户的缺省租户。 */
    private static String tenantId(String details) {
        JsonNode node = jsonObject(details, "bad_request_details");
        JsonNode tenantId = node == null ? null : node.get(TxnTokens.TENANT_ID);
        if (tenantId == null || tenantId.isNull()) {
            return null;
        }
        if (!tenantId.isString() || tenantId.stringValue().isBlank()) {
            throw TtsDeniedException.invalidRequest("bad_request_details");
        }
        return tenantId.stringValue();
    }

    /** JSON 对象原文（草案第 11.1 节，不另做 base64）；没给时为 {@code null}。 */
    private static JsonNode jsonObject(String value, String reason) {
        if (value == null) {
            return null;
        }
        JsonNode node;
        try {
            node = JsonUtil.getJsonMapper().readTree(value);
        } catch (JacksonException e) {
            throw TtsDeniedException.invalidRequest(reason);
        }
        if (node == null || !node.isObject()) {
            throw TtsDeniedException.invalidRequest(reason);
        }
        return node;
    }

    /** {@code request_context} 里只作记录的值；{@code authn} 由本端点按主体令牌定，不取申请方给的。 */
    private static String contextValue(JsonNode context, String name) {
        JsonNode value = context == null ? null : context.get(name);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isString() || !CONTEXT_VALUE.matcher(value.stringValue()).matches()) {
            throw TtsDeniedException.invalidRequest("bad_request_context");
        }
        return value.stringValue();
    }

    /** user 的业务上下文规则，再核登记的 Keycloak 用户 ID 与令牌的 {@code sub}。 */
    private SecurityUser resolve(Jwt subject, String tenantId) {
        SecurityContextResult result = securityContext.resolve(subject.getClaimAsString(SubjectTokenValidator.USER_ID), tenantId);
        String reason = switch (result.getStatus()) {
            case OK -> null;
            case USER_NOT_FOUND -> "user_not_found";
            case DISABLED -> "user_disabled";
            case TENANT_DENIED -> "tenant_denied";
            case SUBJECT_MISMATCH -> "subject_mismatch";
            case TXN_TOKEN_REJECTED -> throw new IllegalStateException("业务上下文规则不该返回 " + result.getStatus());
        };
        if (reason != null) {
            throw TtsDeniedException.invalidRequest(reason);
        }
        SecurityUser user = result.getUser();
        if (!Objects.equals(user.getIdpSubject(), subject.getSubject())) {
            throw TtsDeniedException.invalidRequest("subject_mismatch");
        }
        return user;
    }

    /** 要的每个范围都由登记的范围满足（{@link TxnTokens#satisfies}）。 */
    private void requireRegistered(String requester, Set<String> scopes) {
        Set<String> registered = new HashSet<>(properties.getRequesters().get(requester).getScopes());
        if (!scopes.stream().allMatch(scope -> TxnTokens.satisfies(registered, scope))) {
            throw new TtsDeniedException(TtsDeniedException.INVALID_SCOPE, "scope_not_registered");
        }
    }

    private ResponseEntity<Map<String, Object>> unavailable(String requester, String reason, RuntimeException e) {
        count(requester, "unavailable", reason);
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        // 只写起因的类名：连接错误的消息可能带地址。
        log.warn("事务令牌暂时签不出：申请方 {}，{}（{}）", requester, reason, root.getClass().getSimpleName());
        return noStore(ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)).build();
    }

    private void count(String requester, String result, String reason) {
        registry.counter(METRIC, "requester", requester, "result", result, "reason", reason).increment();
    }

    /** RFC 8693 第 2.2.1 节；签发的范围与请求的不同时才带 {@code scope}（RFC 6749 第 5.1 节）。 */
    private static ResponseEntity<Map<String, Object>> issued(TxnTokenIssuer.IssuedTxnToken issued, String scope, String requestedScope) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("access_token", issued.token());
        body.put("issued_token_type", TxnTokens.TOKEN_TYPE);
        body.put("token_type", "N_A");
        body.put("expires_in", issued.expiresIn());
        if (!scope.equals(requestedScope)) {
            body.put("scope", scope);
        }
        return noStore(ResponseEntity.ok()).contentType(MediaType.APPLICATION_JSON).body(body);
    }

    /** RFC 6749 第 5.2 节：只有 {@code error} 与 {@code error_description}。 */
    private static ResponseEntity<Map<String, Object>> denied(TtsDeniedException e) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", e.error());
        body.put("error_description", e.reason());
        return noStore(ResponseEntity.status(e.status())).contentType(MediaType.APPLICATION_JSON).body(body);
    }

    private static ResponseEntity.BodyBuilder noStore(ResponseEntity.BodyBuilder response) {
        return response.cacheControl(CacheControl.noStore()).header(HttpHeaders.PRAGMA, "no-cache");
    }

    /**
     * 格式核对过的请求。
     *
     * @param subjectToken   主体令牌
     * @param requestedScope 请求里的 {@code scope} 原文
     * @param scopes         解析出的范围，去重、保持顺序
     * @param tenantId       请求的租户，没给为 {@code null}
     * @param clientIp       原请求的来源地址，没给为 {@code null}
     * @param transport      原请求的传输方式，没给为 {@code null}
     */
    private record TokenRequest(String subjectToken, String requestedScope, Set<String> scopes, String tenantId, String clientIp,
                                String transport) {
    }
}
