package com.ingot.framework.security.credential.policy;

import java.util.List;
import java.util.Map;

import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * PasswordPolicyUtil
 *
 * @author jy
 * @since 2026/1/30
 */
public class PasswordPolicyUtil {

    /** 策略编译与快照准入使用相同整数语义，兼容存量十进制整数字符串。 */
    public static int integer(String field, Object value) {
        try {
            int result = Integer.parseInt(String.valueOf(value));
            boolean valid = switch (field) {
                case "checkCount", "length", "minLength", "maxLength" -> result > 0;
                case "graceLoginCount" -> result >= 0 && result <= 32;
                case "maxDays", "validHours", "warningDaysBefore" -> result >= 0;
                default -> false;
            };
            if (valid) return result;
        } catch (NumberFormatException ignored) {
            // 不将原值带入异常。
        }
        throw new IllegalStateException("Invalid numeric credential policy");
    }

    /**
     * 创建密码强度策略
     */
    public static PasswordStrengthPolicy createStrengthPolicy(Map<String, Object> config, int priority) {
        PasswordStrengthPolicy policy = new PasswordStrengthPolicy() {
            @Override
            public int getPriority() {
                return priority;
            }
        };

        // 设置配置参数
        if (config.containsKey("minLength")) {
            policy.setMinLength(integer("minLength", config.get("minLength")));
        }
        if (config.containsKey("maxLength")) {
            policy.setMaxLength(integer("maxLength", config.get("maxLength")));
        }
        if (config.containsKey("requireUppercase")) {
            policy.setRequireUppercase((Boolean) config.get("requireUppercase"));
        }
        if (config.containsKey("requireLowercase")) {
            policy.setRequireLowercase((Boolean) config.get("requireLowercase"));
        }
        if (config.containsKey("requireDigit")) {
            policy.setRequireDigit((Boolean) config.get("requireDigit"));
        }
        if (config.containsKey("requireSpecialChar")) {
            policy.setRequireSpecialChar((Boolean) config.get("requireSpecialChar"));
        }
        if (config.containsKey("specialChars")) {
            policy.setSpecialChars((String) config.get("specialChars"));
        }
        if (config.containsKey("forbiddenPatterns")) {
            @SuppressWarnings("unchecked")
            List<String> patterns = (List<String>) config.get("forbiddenPatterns");
            policy.setForbiddenPatterns(patterns);
        }
        if (config.containsKey("forbidUserAttributes")) {
            policy.setForbidUserAttributes((Boolean) config.get("forbidUserAttributes"));
        }

        return policy;
    }

    /**
     * 创建密码历史策略
     */
    public static PasswordHistoryPolicy createHistoryPolicy(Map<String, Object> config, int priority, PasswordEncoder passwordEncoder) {
        PasswordHistoryPolicy policy = new PasswordHistoryPolicy(passwordEncoder) {
            @Override
            public int getPriority() {
                return priority;
            }
        };

        // 设置配置参数
        if (config.containsKey("enabled")) {
            policy.setEnabled((Boolean) config.get("enabled"));
        }
        if (config.containsKey("checkCount")) {
            policy.setCheckCount(integer("checkCount", config.get("checkCount")));
        }

        return policy;
    }

    /**
     * 创建密码过期策略
     */
    public static PasswordExpirationPolicy createExpirationPolicy(Map<String, Object> config, int priority) {
        PasswordExpirationPolicy policy = new PasswordExpirationPolicy();
        policy.setPriority(priority);

        // 设置配置参数
        if (config.containsKey("enabled")) {
            policy.setEnabled((Boolean) config.get("enabled"));
        }
        if (config.containsKey("maxDays")) {
            policy.setMaxDays(integer("maxDays", config.get("maxDays")));
        }
        if (config.containsKey("warningDaysBefore")) {
            policy.setWarningDaysBefore(integer("warningDaysBefore", config.get("warningDaysBefore")));
        }
        if (config.containsKey("graceLoginCount")) {
            policy.setGraceLoginCount(integer("graceLoginCount", config.get("graceLoginCount")));
        }

        return policy;
    }

}
