package com.ingot.framework.gateway.rule.client.challenge.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import com.ingot.cloud.security.api.model.enums.ChallengeCaptchaType;
import com.ingot.framework.gateway.rule.client.challenge.model.ChallengePolicy;
import com.ingot.framework.gateway.rule.client.challenge.model.ChallengeTrigger;
import com.ingot.framework.gateway.rule.client.model.EndpointPattern;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

/**
 * {@link CompiledChallengePolicy} 跳过 SMS/EMAIL 与 {@code /vc} 路径，以及 {@code matchByScope}。
 *
 * @author jy
 * @since 1.0.0
 */
class CompiledChallengePolicyTest {

    @Test
    void compile_skipsUnsupportedType() {
        ChallengePolicy sms = ChallengePolicy.builder()
                .code("sms")
                .enabled(true)
                .challengeType("SMS")
                .trigger(ChallengeTrigger.ALWAYS)
                .patternList(List.of(EndpointPattern.of("/bff/auth/platform/login", "POST")))
                .priority(0)
                .build();
        CompiledChallengePolicy compiled = CompiledChallengePolicy.compile(List.of(sms), code -> null);
        assertThat(compiled.match("/bff/auth/platform/login", HttpMethod.POST, ChallengeTrigger.ALWAYS)).isNull();
        assertThat(compiled.all()).isEmpty();
    }

    @Test
    void compile_skipsVcPath() {
        ChallengePolicy vc = ChallengePolicy.builder()
                .code("vc")
                .enabled(true)
                .challengeType(ChallengeCaptchaType.VALUE_SLIDER)
                .trigger(ChallengeTrigger.ALWAYS)
                .patternList(List.of(EndpointPattern.of("/vc/**", "ANY")))
                .priority(0)
                .build();
        CompiledChallengePolicy compiled = CompiledChallengePolicy.compile(List.of(vc), code -> null);
        assertThat(compiled.match("/vc/image/check", HttpMethod.POST, ChallengeTrigger.ALWAYS)).isNull();
        assertThat(compiled.all()).isEmpty();
    }

    @Test
    void compile_matchesSupportedLoginPath() {
        ChallengePolicy login = ChallengePolicy.builder()
                .code("login-always")
                .enabled(true)
                .challengeType(ChallengeCaptchaType.VALUE_SLIDER)
                .trigger(ChallengeTrigger.ALWAYS)
                .scope("login")
                .patternList(List.of(EndpointPattern.of("/bff/auth/platform/login", "POST")))
                .priority(0)
                .build();
        ChallengePolicy anon = ChallengePolicy.builder()
                .code("anon-rl")
                .enabled(true)
                .challengeType(ChallengeCaptchaType.VALUE_SLIDER)
                .trigger(ChallengeTrigger.ON_RATE_LIMIT)
                .scope("e2e-anon")
                .patternList(List.of(EndpointPattern.of("/iam/**", "ANY")))
                .priority(10)
                .build();
        CompiledChallengePolicy compiled = CompiledChallengePolicy.compile(List.of(login, anon), code -> null);
        assertThat(compiled.match("/bff/auth/platform/login", HttpMethod.POST, ChallengeTrigger.ALWAYS))
                .isNotNull()
                .extracting(ChallengePolicy::getCode)
                .isEqualTo("login-always");
        assertThat(compiled.matchByScope("/bff/auth/platform/login", HttpMethod.POST, "login"))
                .isNotNull()
                .extracting(ChallengePolicy::getCode)
                .isEqualTo("login-always");
        assertThat(compiled.matchByScope("/iam/user", HttpMethod.POST, "login")).isNull();
        assertThat(compiled.matchByScope("/iam/user", HttpMethod.POST, "e2e-anon"))
                .isNotNull()
                .extracting(ChallengePolicy::getScope)
                .isEqualTo("e2e-anon");
        assertThat(compiled.matchByScope("/bff/auth/platform/login", HttpMethod.POST, "e2e-anon")).isNull();
        assertThat(compiled.matchByScope("/bff/auth/platform/login", HttpMethod.POST, "")).isNull();
    }

    @Test void uploadPreflightResolvesBothKeysInOneSnapshotAndRejectsConflicts() {
        String check="/inner/file/v1/transfer-checks", put="/files/v1/uploads/one";
        var alias=EndpointPattern.of(check,"POST");
        var external=EndpointPattern.of("/files/v1/uploads/*","PUT");
        var old=ChallengePolicy.builder().enabled(true).code("old").scope("one").challengeType("SLIDER")
                .trigger(ChallengeTrigger.ALWAYS).patternList(List.of(alias)).build();
        assertThat(CompiledChallengePolicy.compile(List.of(old),null).uploadRules(put,check).always()).isSameAs(old);
        old.setPatternList(List.of(alias,external));
        assertThat(CompiledChallengePolicy.compile(List.of(old),null).uploadRules(put,check).always()).isSameAs(old);
        var other=ChallengePolicy.builder().enabled(true).code("new").scope("two").challengeType("SLIDER")
                .trigger(ChallengeTrigger.ALWAYS).patternList(List.of(external)).build();
        var conflict=CompiledChallengePolicy.compile(List.of(old,other),null);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,()->conflict.uploadRules(put,check));
    }

    @Test
    void preflightRejectsMissingGroupUnsupportedAliasAndInvalidPath() {
        String check = "/inner/file/v1/transfer-checks";
        String put = "/files/v1/uploads/one";
        var rule = ChallengePolicy.builder().enabled(true).code("check").scope("one")
                .challengeType("SMS").trigger(ChallengeTrigger.ALWAYS)
                .patternList(List.of(EndpointPattern.of(check, "POST"))).build();
        var unsupported = CompiledChallengePolicy.compile(List.of(rule), null);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> unsupported.uploadRules(put, check));
        rule.setChallengeType("SLIDER");
        rule.setGroupCode("uploads");
        var missing = CompiledChallengePolicy.compile(List.of(rule), code -> null);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> missing.uploadRules(put, check));
        var broken = CompiledChallengePolicy.compile(List.of(rule),
                code -> List.of(EndpointPattern.of("/files/v1/uploads/{", "PUT")));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> broken.uploadRules(put, check));
    }

    @Test
    void ordinaryFileRoutesRequireCompleteRulesAndChooseBothTriggersTogether() {
        var rule = ChallengePolicy.builder().enabled(true).code("read").groupCode("gallery")
                .challengeType("SLIDER").scope("gallery").trigger(ChallengeTrigger.ALWAYS).build();
        String path = "/file/v1/thumbnails/batch";
        var valid = EndpointPattern.of("/file/v1/**", "POST");
        var active = CompiledChallengePolicy.compile(List.of(rule), key -> List.of(valid));
        assertThat(active.fileRules(path, HttpMethod.POST).always()).isSameAs(rule);
        assertThat(active.fileRules(path, HttpMethod.GET).always()).isNull();
        for (var broken : List.of(CompiledChallengePolicy.compile(List.of(rule), key -> null),
                CompiledChallengePolicy.compile(List.of(rule), key -> List.of()),
                CompiledChallengePolicy.compile(List.of(rule), key -> List.of(valid, EndpointPattern.of("/{", "POST"))),
                CompiledChallengePolicy.compile(List.of(rule), key -> List.of(EndpointPattern.of("/file/**", "BAD"))))) {
            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                    () -> broken.fileRules(path, HttpMethod.POST));
        }
        assertThat(CompiledChallengePolicy.empty().fileRules(path, HttpMethod.POST).always()).isNull();
    }
}
