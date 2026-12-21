package com.spring.cloud.alert.service.release;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.SQLException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 启动时的索引体检：在位 / 缺失 / 顺序反了 / 查不动，四种结论各一条。
 * <p>
 * 这里断言的是「结论」而不是日志文本：日志是给人看的，状态是给测试与（将来的）端点看的，
 * 把断言绑在中文日志上，改一个字就红一片，而真正的行为没变。
 */
class ReleaseSchemaCheckTest {

    private final JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);

    @Test
    @DisplayName("索引在、列顺序对：OK")
    void reportsOkWhenIndexInPlace() {
        when(jdbcTemplate.queryForList(anyString(), eq(String.class)))
                .thenReturn(List.of("image_tag", "kind"));

        ReleaseSchemaCheck check = new ReleaseSchemaCheck(jdbcTemplate);

        assertEquals(ReleaseSchemaCheck.State.OK, check.state());
        assertEquals(List.of("image_tag", "kind"), check.columns());
    }

    @Test
    @DisplayName("索引不存在：MISSING，并给出可以直接粘的 ALTER")
    void reportsMissingWhenIndexAbsent() {
        when(jdbcTemplate.queryForList(anyString(), eq(String.class))).thenReturn(List.of());

        ReleaseSchemaCheck check = new ReleaseSchemaCheck(jdbcTemplate);

        assertEquals(ReleaseSchemaCheck.State.MISSING, check.state());
        assertTrue(check.columns().isEmpty());
        assertEquals("ALTER TABLE release_record ADD KEY idx_release_image (image_tag, kind);",
                check.alterStatement());
    }

    @Test
    @DisplayName("列顺序反了也算没有：半条索引对 ?image= 没用")
    void reportsMissingWhenOrderReversed() {
        when(jdbcTemplate.queryForList(anyString(), eq(String.class)))
                .thenReturn(List.of("kind", "image_tag"));

        ReleaseSchemaCheck check = new ReleaseSchemaCheck(jdbcTemplate);

        assertEquals(ReleaseSchemaCheck.State.MISSING, check.state());
        assertEquals(List.of("kind", "image_tag"), check.columns());
    }

    @Test
    @DisplayName("查不动（表还没建 / 没权限）：UNKNOWN，绝不把服务挡在门外")
    void reportsUnknownWhenQueryFails() {
        when(jdbcTemplate.queryForList(anyString(), eq(String.class)))
                .thenThrow(new BadSqlGrammarException("索引体检", "SELECT ...", new SQLException("no such table")));

        ReleaseSchemaCheck check = assertDoesNotThrow(() -> new ReleaseSchemaCheck(jdbcTemplate));

        assertEquals(ReleaseSchemaCheck.State.UNKNOWN, check.state());
        assertTrue(check.columns().isEmpty());
    }
}
