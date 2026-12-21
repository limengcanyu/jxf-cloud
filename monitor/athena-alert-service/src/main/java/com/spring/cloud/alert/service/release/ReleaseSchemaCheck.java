package com.spring.cloud.alert.service.release;

import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;

/**
 * 启动时看一眼「按镜像查记录」那条索引在不在：代码上线了、索引没加，是一种很安静的坏状态。
 * <p>
 * 那条索引只写进建表脚本（{@code CREATE TABLE IF NOT EXISTS}），已有库跑这个脚本什么都不发生；
 * 现网要人手工 {@code ALTER TABLE ... ADD KEY} 一次。漏了这一步，服务照常启动、
 * {@code /release/*} 全部返回 200，只是「横跳史」与 {@code ?image=} 退回全表扫——
 * 在记录攒到万级之前，它也不慢到能被发现。
 * <p>
 * 所以这里只做两件事：查一次、把结论说清楚。**不建索引**：启动期 DDL 会锁表、多实例会撞车，
 * 失败之后是「起来了但没索引」还是「没起来」也说不清；索引是运维动作，服务的责任是把
 * 「现在没有」说清楚（与 {@code release.sh --status} 里「读不到就写算不出、不猜」同一个立场）。
 * <p>
 * **永不抛异常**：构造函数抛异常会让整个 Spring 上下文起不来。一个结构体检把服务挡在门外，
 * 比它想防的问题严重得多；而且「库不可用」「没权限」这两种成因本来就不该由这个组件定性。
 * <p>
 * 只查这一条：另外两个索引是建表就有、除非整表重建否则不会缺；漏的只可能是后加的那条。
 */
@Slf4j
@Component
public class ReleaseSchemaCheck {

    /** 索引名是常量，直接拼进 SQL，不吃外部输入。 */
    static final String INDEX_NAME = "idx_release_image";

    /**
     * 列顺序也要对：{@code (kind, image_tag)} 对横跳史有用、对 {@code ?image=} 完全没用（最左前缀），
     * 存在但顺序不对等于半条索引，必须和「没有」一样报出来。
     */
    static final List<String> INDEX_COLUMNS = List.of("image_tag", "kind");

    static final String ALTER_STATEMENT =
            "ALTER TABLE release_record ADD KEY idx_release_image (image_tag, kind);";

    private static final String QUERY = "SELECT COLUMN_NAME FROM information_schema.STATISTICS"
            + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'release_record'"
            + " AND INDEX_NAME = 'idx_release_image' ORDER BY SEQ_IN_INDEX";

    /** 启动时那一次查询的结论；服务起来之后不会变。 */
    public enum State {
        /** 索引在，列顺序也对。 */
        OK,
        /** 索引不存在，或列顺序反了。 */
        MISSING,
        /** 没查成：表不存在、库连不上、没权限。 */
        UNKNOWN
    }

    private final State state;

    private final List<String> columns;

    public ReleaseSchemaCheck(JdbcTemplate jdbcTemplate) {
        List<String> found;
        State decided;
        try {
            found = jdbcTemplate.queryForList(QUERY, String.class).stream()
                    .filter(Objects::nonNull)
                    .toList();
            decided = INDEX_COLUMNS.equals(found) ? State.OK : State.MISSING;
        } catch (DataAccessException e) {
            // 表还没建好、库还没起来、账号没 information_schema 权限：都按「没查成」处理
            found = List.of();
            decided = State.UNKNOWN;
            log.warn("没查成发布记录索引（表不存在、库不可用或没权限），不影响启动：{}", e.getMessage());
        }
        this.columns = found;
        this.state = decided;
        if (decided == State.MISSING) {
            log.warn("release_record 缺 {}（现在是 {}）：按镜像查记录会退回全表扫。"
                    + "补上这条索引（只跑一次，重复执行会报 Duplicate key name）：{}",
                    INDEX_NAME, found.isEmpty() ? "不存在" : found, ALTER_STATEMENT);
        } else if (decided == State.OK) {
            log.info("发布记录索引在位：{} {}", INDEX_NAME, INDEX_COLUMNS);
        }
    }

    public State state() {
        return state;
    }

    /** 库里实际读到的列顺序；{@link State#UNKNOWN} 时是空表。 */
    public List<String> columns() {
        return columns;
    }

    /** 缺索引时可以直接粘的那句；{@link State#OK}/{@link State#UNKNOWN} 时也给，方便人手工补。 */
    public String alterStatement() {
        return ALTER_STATEMENT;
    }
}
