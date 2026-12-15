package com.ingot.framework.data.mybatis.plugins;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * <p>SQL 调试仅保留模板，不还原凭证、密文或索引值。</p>
 * @author jy
 * @since 1.0.0
 */
class DruidSqlLogFilterTest {
    @Test
    void preparedSqlDoesNotExposeInlineAccountValues() {
        String template = DruidSqlLogFilter.logTemplate(
                "UPDATE iam_account SET username='F1.sensitive', phone_idx='sensitive' WHERE id=?", "mysql");
        assertNotNull(template);
        assertTrue(template.contains("iam_account"));
        assertFalse(template.contains("sensitive"));
    }
}
