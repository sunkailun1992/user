package com.kellen.auth.tts;

import com.kellen.security.identity.openbao.TransitOperations;
import com.kellen.security.txn.TxnTokens;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSSigner;
import com.nimbusds.jose.jca.JCAContext;
import com.nimbusds.jose.util.Base64URL;

import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 经 OpenBao Transit 签 ES256 的 {@link JWSSigner}，私钥不出 OpenBao。签名用的版本取自头部的 {@code kid}
 * （{@code <钥名>.v<版本>}，调用方按 {@link TxnSigningKeys#active()} 写），头部写的就是实际签名的版本。Transit 以
 * {@code marshaling_algorithm=jws} 返回 64 字节的 R‖S（RFC 7518 第 3.4 节），直接作为 JWS 的第三段。
 *
 * <p>Transit 不可用时 {@link #sign} 抛 {@code TransitUnavailableException}；经 {@code JWSObject#sign} 调用时 Nimbus 把签名器抛的
 * 运行时异常都包成 {@link JOSEException}（起因保留），令牌端点按起因回 503。</p>
 *
 * @author 孙凯伦
 */
public class TransitJwsSigner implements JWSSigner {

    private final TransitOperations transit;

    private final String keyName;

    /** {@code <钥名>.v<版本>}：版本从 1 起、不带前导零，最多 9 位（在 int 范围内）。 */
    private final Pattern keyId;

    private final JCAContext jcaContext = new JCAContext();

    /**
     * @param transit Transit 客户端
     * @param keyName Transit 钥名
     */
    public TransitJwsSigner(TransitOperations transit, String keyName) {
        this.transit = Objects.requireNonNull(transit, "transit");
        this.keyName = Objects.requireNonNull(keyName, "keyName");
        this.keyId = Pattern.compile(Pattern.quote(keyName) + "\\.v([1-9][0-9]{0,8})");
    }

    @Override
    public Base64URL sign(JWSHeader header, byte[] signingInput) throws JOSEException {
        if (!JWSAlgorithm.ES256.equals(header.getAlgorithm())) {
            throw new JOSEException("只支持 ES256，头部的算法是 " + header.getAlgorithm());
        }
        return Base64URL.encode(transit.signJws(keyName, version(header.getKeyID()), signingInput));
    }

    /** {@code kid} 必须正好是 {@code <钥名>.v<版本>}，与 {@link TxnTokens#keyId} 的写法一致。 */
    private int version(String kid) throws JOSEException {
        Matcher matcher = kid == null ? null : keyId.matcher(kid);
        if (matcher == null || !matcher.matches()) {
            throw new JOSEException("头部的 kid 不是签名钥 " + keyName + " 的版本：" + kid);
        }
        return Integer.parseInt(matcher.group(1));
    }

    @Override
    public Set<JWSAlgorithm> supportedJWSAlgorithms() {
        return Set.of(JWSAlgorithm.ES256);
    }

    @Override
    public JCAContext getJCAContext() {
        return jcaContext;
    }
}
