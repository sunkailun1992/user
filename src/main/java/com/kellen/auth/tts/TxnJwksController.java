package com.kellen.auth.tts;

import com.kellen.security.identity.openbao.TransitUnavailableException;
import com.kellen.security.txn.TxnTokens;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 公钥集合（RFC 7517）：{@code GET /internal/tts/jwks}，类型 {@code application/jwk-set+json}（RFC 7517 第 8.5.1 节）。
 * 只在内部 mTLS 端口上提供、不要访问令牌（user 的 {@code permit-paths} 含 {@code /internal/tts/**}），调用方由 HTTP 策略的路由
 * {@code user-tts} 限定。读不到 Transit 时回 503。与 {@link TtsConfiguration} 同一个生效条件。
 *
 * @author 孙凯伦
 */
@RestController
@Conditional(TtsConfiguration.OnServiceIdentity.class)
public class TxnJwksController {

    private static final Logger log = LoggerFactory.getLogger(TxnJwksController.class);

    private static final MediaType JWK_SET = MediaType.parseMediaType("application/jwk-set+json");

    private final TxnSigningKeys signingKeys;

    /**
     * @param signingKeys 签名钥的轮换阶段
     */
    public TxnJwksController(TxnSigningKeys signingKeys) {
        this.signingKeys = signingKeys;
    }

    /**
     * @return 此刻发布的公钥集合，只含公钥
     */
    @GetMapping(TxnTokens.JWKS_PATH)
    public ResponseEntity<String> jwks() {
        return ResponseEntity.ok().contentType(JWK_SET).body(signingKeys.published().toPublicJWKSet().toString());
    }

    /**
     * 读不到 Transit：回 503，各服务按公钥集合暂不可用处理。日志只写起因的类名（连接错误的消息可能带地址）。
     *
     * @param e Transit 不可用
     * @return 503
     */
    @ExceptionHandler(TransitUnavailableException.class)
    public ResponseEntity<Void> transitUnavailable(TransitUnavailableException e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        log.warn("公钥集合暂不可用：读不到 Transit 的签名钥（{}）", root.getClass().getSimpleName());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
    }
}
