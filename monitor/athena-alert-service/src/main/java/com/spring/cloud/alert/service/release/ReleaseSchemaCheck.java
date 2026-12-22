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

    /** 一次查询的结论；{@code note} 只在 {@link State#UNKNOWN} 时有值（异常消息），给人看为什么没查成。 */
    public record Result(State state, List<String> columns, String note) {
    }

    private final JdbcTemplate jdbcTemplate;

    private final State state;

    private final List<String> columns;

    public ReleaseSchemaCheck(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
        Result startup = check();
        this.columns = startup.columns();
        this.state = startup.state();
        if (state == State.UNKNOWN) {
            log.warn("没查成发布记录索引（表不存在、库不可用或没权限），不影响启动：{}", startup.note());
        } else if (state == State.MISSING) {
            log.warn("release_record 缺 {}（现在是 {}）：按镜像查记录会退回全表扫。"
                    + "补上这条索引（只跑一次，重复执行会报 Duplicate key name）：{}",
                    INDEX_NAME, columns.isEmpty() ? "不存在" : columns, ALTER_STATEMENT);
        } else {
            log.info("发布记录索引在位：{} {}", INDEX_NAME, INDEX_COLUMNS);
        }
    }

    /**
     * 现查一次：{@code /release/schema} 每次调用都走这里，不做缓存。
     * <p>
     * 为什么要现查：这个端点存在的全部理由就是「刚跑完 ALTER 的人能立刻看到 OK」。字典表的一次读很便宜，
     * 缓存换回来的只有「修好了还报缺」。
     * <p>
     * 与构造函数里那次（{@link #state()}）的区别只是时机：那次负责启动时打一行日志，这次负责回答「现在呢」。
     */
    public Result check() {
        try {
            List<String> found = jdbcTemplate.queryForList(QUERY, String.class).stream()
                    .filter(Objects::nonNull)
                    .toList();
            return new Result(INDEX_COLUMNS.equals(found) ? State.OK : State.MISSING, found, null);
        } catch (DataAccessException e) {
            // 表还没建好、库还没起来、账号没 information_schema 权限：都按「没查成」处理。
            // 取最里层的原因：Spring 那层的 getMessage() 是「bad SQL grammar [...]」，真正有用的
            // 「Table ... doesn't exist」在 cause 里，拿外层消息等于让人自己猜。
            Throwable cause = e.getMostSpecificCause();
            String note = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
            return new Result(State.UNKNOWN, List.of(), note);
        }
    }

    /** 启动那一刻的结论；回答「现在呢」要用 {@link #check()}。 */
    public State state() {
        return state;
    }

    /** 启动那一刻读到的列顺序；{@link State#UNKNOWN} 时是空表。 */
    public List<String> columns() {
        return columns;
    }

    /** 缺索引时可以直接粘的那句；{@link State#OK}/{@link State#UNKNOWN} 时也给，方便人手工补。 */
    public String alterStatement() {
        return ALTER_STATEMENT;
    }
}
