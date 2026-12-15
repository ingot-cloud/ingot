import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.time.Instant;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import com.ingot.framework.commons.utils.SecretPolicy;
import com.ingot.framework.commons.utils.SessionAuthoritySignature;
import com.ingot.framework.security.oauth2.jwt.CustomJwtValidators;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

/**
 * <p>独立进程只用生成的凭据测试公钥缓存、调用方向和失联停用。标准输出仅有检查结果。</p>
 * @author jy
 * @since 1.0.0
 */
public final class PolicyProbe {
    private static final List<String> CALLERS = List.of("bff", "gateway", "iam", "member", "security", "auth-mutation", "iam-mutation");
    private static final Map<String, String> OLD = new HashMap<>();
    private static final String SECRET = System.getenv("TEST_LEGACY");
    private static final String SIGNED = Instant.now().toString();
    private static final String PATH = "/test";
    private static final String METHOD = "POST";

    private static String token(RSAKey key) throws Exception {
        var token = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(),
                new JWTClaimsSet.Builder().subject("probe").expirationTime(Date.from(Instant.now().plusSeconds(300))).build());
        token.sign(new RSASSASigner(key));
        return token.serialize();
    }

    private static boolean verify(String caller, String signature) {
        return SessionAuthoritySignature.verify(SECRET, caller, SIGNED, METHOD, PATH, Map.of(), signature);
    }

    private static void check(boolean value) {
        if (!value) throw new AssertionError("Policy mismatch");
    }

    /** 由隔离测试驱动器逐步触发，不接受外部请求。 */
    public static void main(String[] args) throws Exception {
        var key = new RSAKeyGenerator(2048).keyID("first").generate();
        var replacement = new RSAKeyGenerator(2048).keyID("second").generate();
        var decoder = NimbusJwtDecoder.withPublicKey(key.toRSAPublicKey()).build();
        var fresh = NimbusJwtDecoder.withPublicKey(replacement.toRSAPublicKey()).build();
        decoder.setJwtValidator(CustomJwtValidators::validateKey);
        fresh.setJwtValidator(CustomJwtValidators::validateKey);
        String jwt = token(key);
        String next = token(replacement);
        var commands = new BufferedReader(new InputStreamReader(System.in));
        System.out.println("READY");
        String command;
        while ((command = commands.readLine()) != null) {
            try {
                if (command.equals("expired")) {
                    try { SecretPolicy.jwtApprovals("sim"); throw new AssertionError(); }
                    catch (IllegalStateException expected) { /* 超期不得执行工单 */ }
                    for (String use : List.of("jwt", "ledger", "h2", "hmac-iam")) {
                        try { SecretPolicy.allows(use, "first"); throw new AssertionError(); }
                        catch (IllegalStateException expected) { /* 超期停用 */ }
                    }
                } else {
                    boolean denied = command.equals("blocked");
                    boolean initial = command.equals("legacy");
                    check(SecretPolicy.jwtApprovals("another").isEmpty());
                    check(SecretPolicy.jwtApprovals("sim").equals(initial ? List.of()
                            : List.of(new SecretPolicy.JwtApproval("ticket", "revoke", "first", null))));
                    check(SecretPolicy.permittedHeader(jwt) != denied);
                    try { decoder.decode(jwt); check(!denied); }
                    catch (JwtException failure) { check(denied); }
                    fresh.decode(next);
                    check(SecretPolicy.permittedHeader(next));
                    check(SecretPolicy.allows("h2", "k1") != denied);
                    check(SecretPolicy.allows("ledger", "legacy") != denied);
                    check(SecretPolicy.matchesScope("test:sim") && !SecretPolicy.matchesScope("prod:sim"));
                    check(SecretPolicy.permitsSuite("field-iam", "d1", "AES256GCM") != denied);
                    check(!SecretPolicy.permitsSuite("field-iam", "d1", "SM4GCM"));
                    check(SecretPolicy.permitsSuite("field-iam", "d2", "SM4GCM") != initial);
                    check(SecretPolicy.permitsSuite("fieldindex-iam", "i1", "HMAC-SHA256"));
                    for (String caller : CALLERS) {
                        String signature = SessionAuthoritySignature.sign(SECRET, caller, SIGNED, METHOD, PATH, Map.of());
                        if (initial) OLD.put(caller, signature);
                        check(signature.startsWith("v2.next.") != initial);
                        check(verify(caller, signature));
                        check(verify(caller, OLD.get(caller)) != denied);
                        check(!verify(caller, "v2.forged." + signature));
                        check(!verify(caller.equals("iam-mutation") ? "auth-mutation" : "iam-mutation", signature));
                    }
                }
                System.out.println("PASS");
            } catch (Throwable error) {
                System.out.println("FAIL " + error.getClass().getSimpleName());
            }
        }
    }
}
