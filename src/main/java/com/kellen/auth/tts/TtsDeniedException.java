package com.kellen.auth.tts;

import org.springframework.http.HttpStatus;

import java.util.Objects;

/**
 * 令牌端点拒绝签发（计划取舍 6）：{@link #error()} 是 RFC 6749 第 5.2 节、RFC 8693 第 2.2.2 节的错误码，{@link #reason()} 是写进
 * {@code error_description} 的 ASCII 原因码，不带用户数据。{@value #INVALID_CLIENT} 回 401，其余回 400。
 *
 * <p>只作控制流用：不记堆栈，消息只有错误码与原因码。</p>
 *
 * @author 孙凯伦
 */
public class TtsDeniedException extends RuntimeException {

    /** 参数缺失、重复或不对，或者主体令牌无效、业务上下文规则不允许。 */
    public static final String INVALID_REQUEST = "invalid_request";

    /** 调用方认证不过（RFC 8705 第 2.1 节的 {@code tls_client_auth}）。 */
    public static final String INVALID_CLIENT = "invalid_client";

    /** {@code grant_type} 不是令牌交换。 */
    public static final String UNSUPPORTED_GRANT_TYPE = "unsupported_grant_type";

    /** {@code audience} 不是本信任域（RFC 8693 第 2.2.2 节）。 */
    public static final String INVALID_TARGET = "invalid_target";

    /** {@code scope} 缺失、不认识或超出登记。 */
    public static final String INVALID_SCOPE = "invalid_scope";

    private final String error;

    private final String reason;

    /**
     * @param error  RFC 6749 的错误码
     * @param reason ASCII 原因码
     */
    public TtsDeniedException(String error, String reason) {
        super("拒绝签发事务令牌：" + error + "（" + reason + "）", null, false, false);
        this.error = Objects.requireNonNull(error, "error");
        this.reason = Objects.requireNonNull(reason, "reason");
    }

    static TtsDeniedException invalidRequest(String reason) {
        return new TtsDeniedException(INVALID_REQUEST, reason);
    }

    static TtsDeniedException invalidClient(String reason) {
        return new TtsDeniedException(INVALID_CLIENT, reason);
    }

    /**
     * @return RFC 6749 的错误码
     */
    public String error() {
        return error;
    }

    /**
     * @return ASCII 原因码
     */
    public String reason() {
        return reason;
    }

    /**
     * @return {@value #INVALID_CLIENT} 回 401，其余回 400
     */
    public HttpStatus status() {
        return INVALID_CLIENT.equals(error) ? HttpStatus.UNAUTHORIZED : HttpStatus.BAD_REQUEST;
    }
}
