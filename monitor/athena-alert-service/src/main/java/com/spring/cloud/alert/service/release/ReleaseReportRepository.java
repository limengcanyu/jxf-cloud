package com.spring.cloud.alert.service.release;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 发布记录读写：一张表、三条语句，继续走 JdbcTemplate 不引 ORM。
 */
@Repository
public class ReleaseReportRepository {

    private static final String INSERT = """
            INSERT INTO release_record (application, kind, started_at, finished_at, smoke_ok, request_no, order_id,
                                        passed, failed, ticket_path, image_tag, revision, operator, environment,
                                        trigger_note, batch_no, report_json, received_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    /**
     * 第一列就是 id：报表/历史/详情都要能被单独点名，不加 id 就只能靠 application + 时间碰运气。
     */
    private static final String COLUMNS = "id, application, kind, started_at, finished_at, smoke_ok, request_no, "
            + "order_id, passed, failed, ticket_path, image_tag, revision, operator, environment, trigger_note, "
            + "received_at, batch_no";

    private static final String DETAIL_COLUMNS = COLUMNS + ", report_json";

    private static final RowMapper<ReleaseRecord> ROW_MAPPER = ReleaseReportRepository::toRecord;

    private static final RowMapper<ReleaseRecordDetail> DETAIL_MAPPER = ReleaseReportRepository::toDetail;

    private static final RowMapper<ReleaseHistoryItem> HISTORY_MAPPER = ReleaseReportRepository::toHistoryItem;

    private static final RowMapper<ReleaseBatchRow> BATCH_MAPPER = (rs, rowNum) -> new ReleaseBatchRow(
            rs.getLong("id"), rs.getString("application"), rs.getBoolean("smoke_ok"),
            rs.getString("image_tag"), rs.getString("revision"), instant(rs, "finished_at"),
            rs.getString("operator"));

    /**
     * 一次发布之后、且中间没再发过别的那张回滚单。用 id 而不是 received_at 比先后：
     * id 是自增主键、入库顺序就是 id 顺序，且走主键索引；received_at 撞毫秒时还得再拼一段 id 比较。
     */
    private static final String ROLLBACK_AFTER = """
            SELECT r.id, r.finished_at, r.report_json FROM release_record r
            WHERE r.application = ? AND r.kind = 'rollback' AND r.id > ?
              AND NOT EXISTS (SELECT 1 FROM release_record x
                              WHERE x.application = r.application AND x.kind = 'release'
                                AND x.id > ? AND x.id < r.id)
            ORDER BY r.id ASC
            LIMIT 1
            """;

    private final JdbcTemplate jdbcTemplate;

    public ReleaseReportRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 落一行，返回自增主键——上传回执里带上它，调用方就能直接拼出 {@code /release/record?id=}。
     *
     * @return 自增主键；驱动不给（极少见）时返回 0，调用方据此退回「查最近一条」
     */
    public long insert(ReleaseRecordWrite write) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(INSERT, Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, write.application());
            statement.setString(2, write.kind());
            statement.setTimestamp(3, timestamp(write.startedAt()));
            statement.setTimestamp(4, timestamp(write.finishedAt()));
            statement.setBoolean(5, write.ok());
            statement.setString(6, write.requestNo());
            statement.setString(7, write.orderId());
            statement.setInt(8, write.passed());
            statement.setInt(9, write.failed());
            statement.setString(10, write.ticketPath());
            statement.setString(11, write.imageTag());
            statement.setString(12, write.revision());
            statement.setString(13, write.operator());
            statement.setString(14, write.environment());
            statement.setString(15, write.trigger());
            statement.setString(16, write.batchNo());
            statement.setString(17, write.reportJson());
            statement.setTimestamp(18, timestamp(write.receivedAt()));
            return statement;
        }, keyHolder);
        Number key = keyHolder.getKey();
        return key == null ? 0L : key.longValue();
    }

    /**
     * 一批里所有服务的发布记录，按 id 倒序（新的在前）。
     * <p>
     * 批内行数很少（一批几个服务、偶尔重发一两次），所以一条 SQL 全取回来、在服务层按
     * 「每个服务第一条」归并，比每个服务一次 {@code LIMIT 1} 少打 N 次库。
     * <p>
     * 加 {@code batch_no} 这列之前的老记录是 {@code NULL}，任何批次号都匹配不到它们：那时没有批次概念，
     * 编一个号归进去反而会让人以为「这批当时也发全了」。
     *
     * @param batchNo     变更单号，调用方已确认非空
     * @param environment 只看这个集群，可空（同一批号在 staging 与 prod 可能各发一次）
     */
    public List<ReleaseBatchRow> findBatch(String batchNo, String environment) {
        List<String> conditions = new ArrayList<>(2);
        List<Object> args = new ArrayList<>(2);
        conditions.add("batch_no = ?");
        args.add(batchNo);
        if (environment != null) {
            conditions.add("environment = ?");
            args.add(environment);
        }
        return jdbcTemplate.query("SELECT id, application, smoke_ok, image_tag, revision, finished_at, operator "
                        + "FROM release_record WHERE " + String.join(" AND ", conditions) + " ORDER BY id DESC",
                BATCH_MAPPER, args.toArray());
    }

    /**
     * @param application 为空表示不限服务，取全局最近一条
     */
    public Optional<ReleaseRecord> findLatest(String application) {
        List<ReleaseRecord> rows = application == null
                ? jdbcTemplate.query("SELECT " + COLUMNS + " FROM release_record ORDER BY id DESC LIMIT 1",
                        ROW_MAPPER)
                : jdbcTemplate.query("SELECT " + COLUMNS + " FROM release_record WHERE application = ? "
                        + "ORDER BY id DESC LIMIT 1", ROW_MAPPER, application);
        return rows.stream().findFirst();
    }

    /**
     * 最近一条 + 报告原文（值班要看「哪几条断言红了」）。
     *
     * @param application 为空表示不限服务
     */
    public Optional<ReleaseRecordDetail> findLatestDetail(String application) {
        return findLatestDetail(application, null);
    }

    /**
     * 同上，再按环境筛一层。
     * <p>
     * 这条查询背后是发布单上的「报告原文」那一行：回执没带主键时脚本只能退回 {@code /release/last}，
     * 不分环境就会把 staging 的单子指到 prod 的记录上——点开是别人的报告，等于没链接。
     * <p>
     * 加 {@code environment} 这列之前的老记录是 {@code NULL}，任何环境条件都匹配不到它们：
     * 那时 {@code /release/last} 会 404，人至少知道自己手上这台机器没有记录，而不是看到另一台机器的报告。
     *
     * @param environment 只看这个集群，可空；精确匹配，校验口径与上报的 {@code environment} 相同
     */
    public Optional<ReleaseRecordDetail> findLatestDetail(String application, String environment) {
        List<String> conditions = new ArrayList<>(2);
        List<Object> args = new ArrayList<>(2);
        if (application != null) {
            conditions.add("application = ?");
            args.add(application);
        }
        if (environment != null) {
            conditions.add("environment = ?");
            args.add(environment);
        }
        String where = conditions.isEmpty() ? "" : " WHERE " + String.join(" AND ", conditions);
        List<ReleaseRecordDetail> rows = jdbcTemplate.query("SELECT " + DETAIL_COLUMNS + " FROM release_record"
                + where + " ORDER BY finished_at DESC, id DESC LIMIT 1", DETAIL_MAPPER, args.toArray());
        return rows.stream().findFirst();
    }

    /**
     * 按主键取一条完整记录（含报告原文）。
     *
     * @param id 自增主键，调用方已确认是正整数
     */
    public Optional<ReleaseRecordDetail> findDetailById(long id) {
        List<ReleaseRecordDetail> rows = jdbcTemplate.query(
                "SELECT " + DETAIL_COLUMNS + " FROM release_record WHERE id = ?", DETAIL_MAPPER, id);
        return rows.stream().findFirst();
    }

    /**
     * 按请求号取最近一次（同一请求号可能重发、补传过多次）。
     * <p>
     * 回滚记录的 {@code request_no} 是 {@code NULL}，所以按它查不会命中回滚单——回滚本就不是冒烟。
     * 排序用 {@code received_at}（入库时间）而不是 {@code finished_at}：报告体里的时间可以被补传，
     * 「最近一次这个请求号」问的是最后写进来的那份。
     *
     * @param requestNo 冒烟报告里的请求号，调用方已确认非空
     */
    public Optional<ReleaseRecordDetail> findDetailByRequestNo(String requestNo) {
        List<ReleaseRecordDetail> rows = jdbcTemplate.query(
                "SELECT " + DETAIL_COLUMNS + " FROM release_record WHERE request_no = ? "
                        + "ORDER BY received_at DESC, id DESC LIMIT 1", DETAIL_MAPPER, requestNo);
        return rows.stream().findFirst();
    }

    /**
     * 这张回滚单之前、同服务、入库顺序上最近的那条发布——也就是它撤掉的那一版。
     * <p>
     * 直接按 id 倒序取第一条就够，不需要额外排除什么：{@code rollout undo} 撤的永远是最后一次 rollout，
     * 而它就是这张回滚单之前 id 最大的那条发布。
     */
    private static final String RELEASE_BEFORE = """
            SELECT r.id, r.image_tag, r.revision, r.finished_at FROM release_record r
            WHERE r.application = ? AND r.kind = 'release' AND r.id < ?
            ORDER BY r.id DESC
            LIMIT 1
            """;

    /**
     * 这条发布之后、同服务、且中间没夹新发布的那张回滚单。
     * <p>
     * 「中间夹了新发布就不算」是回滚的语义决定的：{@code rollout undo} 撤的是最后一次 rollout，
     * 所以夹在中间的那次发布才是被撤的那一份，更早的那条不该认领这张回滚单。
     *
     * @param application 发布记录所属服务
     * @param recordId    发布记录的 id，回滚单必须比它晚入库
     */
    public Optional<ReleaseRollbackRef> findRollbackAfter(String application, long recordId) {
        List<ReleaseRollbackRef> rows = jdbcTemplate.query(ROLLBACK_AFTER,
                (rs, rowNum) -> new ReleaseRollbackRef(rs.getLong("id"), instant(rs, "finished_at"),
                        rolledBackTo(rs.getString("report_json"))),
                application, recordId, recordId);
        return rows.stream().findFirst();
    }

    /**
     * 全量发布序列（只给 {@code application} / {@code revision} / {@code image_tag}），按服务和 id 升序——
     * 服务层拿它给每个版本编位次，算回滚跨了几个版本。
     * <p>
     * 不按窗口过滤：跨度的坐标是「这个服务历史上发过什么」，只取窗口内的记录会把位次整体压扁。
     * 记录量级是「每次发布一行」，一次全表的代价远小于让调用方自己拼序列。
     */
    /**
     * 单个服务的发布序列：回滚落库时要算「这次跳了几版」，只需要这一个服务的版本位次。
     * <p>
     * 与无参版本同一个投影、同样按 id 升序，只是多了 {@code application} 过滤——不为了一个服务把
     * 所有服务的发布史都拉回来。不按时间窗过滤：版本位次要讲「从这个版本到那个版本差几格」，
     * 窗口外的那几版一旦缺席，跨度就会凭空变小。
     */
    public List<ReleaseVersionEntry> findReleaseSequence(String application) {
        return findReleaseSequence(application, null);
    }

    public List<ReleaseVersionEntry> findReleaseSequence() {
        return findReleaseSequence((String) null, null);
    }

    /**
     * 发布序列，可按服务、按环境筛（两个都为 {@code null} 即全量）；同一投影、同样按 id 升序。
     * <p>
     * 台账的「还能再退几个版本」靠这张序列算位次：只筛台账的行、不筛位次用的序列，别的集群发过的
     * 镜像会白占一格，「前面还有 2 个」就被多算了——所以按环境看台账时，位次也用同条件的序列。
     */
    public List<ReleaseVersionEntry> findReleaseSequence(String application, String environment) {
        List<String> conditions = new ArrayList<>(3);
        List<Object> args = new ArrayList<>(3);
        conditions.add("kind = ?");
        args.add(ReleaseRecord.KIND_RELEASE);
        if (application != null) {
            conditions.add("application = ?");
            args.add(application);
        }
        if (environment != null) {
            conditions.add("environment = ?");
            args.add(environment);
        }
        String order = application == null ? "application, id" : "id";
        return jdbcTemplate.query("SELECT application, revision, image_tag FROM release_record WHERE "
                        + String.join(" AND ", conditions) + " ORDER BY " + order,
                (rs, rowNum) -> new ReleaseVersionEntry(rs.getString("application"), rs.getString("revision"),
                        rs.getString("image_tag")), args.toArray());
    }

    /**
     * 这张回滚单撤掉的是哪一版：同服务、入库顺序上最近的一条发布。
     *
     * @param application 回滚记录所属服务
     * @param rollbackId  回滚记录的 id，发布必须比它早入库
     */
    public Optional<ReleaseRollbackSource> findReleaseBefore(String application, long rollbackId) {
        List<ReleaseRollbackSource> rows = jdbcTemplate.query(RELEASE_BEFORE,
                (rs, rowNum) -> new ReleaseRollbackSource(rs.getLong("id"), rs.getString("image_tag"),
                        rs.getString("revision"), instant(rs, "finished_at")),
                application, rollbackId);
        return rows.stream().findFirst();
    }

    /**
     * 这个服务历史上有没有发过这个版本：{@code revision} 或 {@code image_tag} 精确命中任意一个即可
     * （{@code rolledBackTo} 的口径本来就允许两种写法）。
     * <p>
     * 不限时间窗——滚回三个月前发过的版本也算「发过」。只认 {@code kind = 'release'}：
     * 回滚单自己也有 {@code revision}，但它记的是回滚后的 revision，不算「发过这个版本」。
     * 加这两列之前的老发布是 {@code NULL}，匹配不上（过渡期的误报面见
     * design/release-rollback-unknown-version.md）。
     */
    /**
     * 窗口内的回滚单，连同它填的目标版本（从 {@code report_json} 里取，那一列没有单独建列）。
     * <p>
     * 只挑回滚单，按 id 升序——调用方要去重后再核对，顺序稳定才谈得上「同一版只查一次」。
     */
    public List<ReleaseRollbackTarget> findRollbackTargets(String application, Instant since) {
        return findRollbackTargets(application, since, null);
    }

    /**
     * 窗口内的回滚记录，带上「撤之前那一版」（配对用子查询）。
     * <p>
     * 环境条件只加在回滚记录 {@code r} 上，配对子查询 {@code p} <b>不加</b>：加这两列之前的老发布
     * {@code environment} 是 {@code NULL}，加了会让 {@code from_revision} 整片丢，回滚跨度从「算得出」
     * 变成「算不出」——那比跨集群混着算更糟。
     */
    public List<ReleaseRollbackTarget> findRollbackTargets(String application, Instant since, String environment) {
        List<String> conditions = new ArrayList<>(4);
        List<Object> args = new ArrayList<>(4);
        conditions.add("r.kind = ?");
        args.add(ReleaseRecord.KIND_ROLLBACK);
        if (since != null) {
            conditions.add("r.finished_at >= ?");
            args.add(timestamp(since));
        }
        if (application != null) {
            conditions.add("r.application = ?");
            args.add(application);
        }
        if (environment != null) {
            conditions.add("r.environment = ?");
            args.add(environment);
        }
        String sql = "SELECT r.application, r.finished_at, r.report_json, p.revision AS from_revision,"
                + " p.image_tag AS from_image FROM release_record r"
                + " LEFT JOIN release_record p ON p.id = (SELECT MAX(x.id) FROM release_record x"
                + " WHERE x.application = r.application AND x.kind = 'release' AND x.id < r.id)"
                + " WHERE " + String.join(" AND ", conditions) + " ORDER BY r.application, r.id";
        return jdbcTemplate.query(sql, (rs, rowNum) -> new ReleaseRollbackTarget(rs.getString("application"),
                rolledBackTo(rs.getString("report_json")), instant(rs, "finished_at"),
                rs.getString("from_revision"), rs.getString("from_image")), args.toArray());
    }

    public boolean hasReleaseWithVersion(String application, String version) {
        List<Boolean> rows = jdbcTemplate.query(
                "SELECT 1 FROM release_record WHERE application = ? AND kind = ? "
                        + "AND (revision = ? OR image_tag = ?) LIMIT 1",
                (rs, rowNum) -> Boolean.TRUE, application, ReleaseRecord.KIND_RELEASE, version, version);
        return !rows.isEmpty();
    }

    /**
     * 启动回填用：按主键取回滚单的 {@code rolledBackTo}（只在 {@code report_json} 里，没有独立列）。
     * 没传、老记录、报告原文解析失败都按「没有」处理。
     */
    public Optional<String> findRolledBackTo(long rollbackId) {
        List<String> rows = jdbcTemplate.query("SELECT report_json FROM release_record WHERE id = ?",
                (rs, rowNum) -> rolledBackTo(rs.getString("report_json")), rollbackId);
        return rows.stream().filter(Objects::nonNull).findFirst();
    }

    /**
     * 回滚目标版本只存在报告原文里，没有独立列：解析失败就当不知道（老记录、手工写坏的），
     * 不能让一条详情因为一个可选字段 500。
     */
    private static String rolledBackTo(String reportJson) {
        if (reportJson == null || reportJson.isBlank()) {
            return null;
        }
        try {
            return JSON.parseObject(reportJson).getString("rolledBackTo");
        } catch (JSONException malformed) {
            return null;
        }
    }

    /**
     * 历史摘要：倒序、最多 limit 条。finished_at 撞秒时用 id 兜底，顺序才稳定。
     * <p>
     * 三个条件都可空，只把用到的拼进 WHERE——避免「没传条件却多一个恒真且永不命中索引的 OR」。
     *
     * @param application   为空表示所有服务混排
     * @param kind          为空表示发布与回滚都要
     * @param finishedSince 只看这个时刻之后结束的（含端点），为空不限
     */
    public List<ReleaseHistoryItem> findHistory(String application, String kind, Instant finishedSince, int limit) {
        return findHistory(application, kind, finishedSince, limit, null);
    }

    /**
     * 同上，多一个镜像条件：精确匹配 {@code image_tag}（老记录的该列为 {@code NULL}，因此永远不命中）。
     *
     * @param image 为空表示不限镜像
     */
    public List<ReleaseHistoryItem> findHistory(String application, String kind, Instant finishedSince, int limit,
                                                String image) {
        return findHistory(application, kind, finishedSince, limit, image, null);
    }

    /**
     * 同上，再多一个操作人条件：精确匹配 {@code operator}。加这一列之前的老记录该列为 {@code NULL}，
     * 所以任何 operator 条件都匹配不到它们——「不知道是谁发的」不该被算进某个人的账上。
     *
     * @param operator 为空表示不限操作人
     */
    public List<ReleaseHistoryItem> findHistory(String application, String kind, Instant finishedSince, int limit,
                                                String image, String operator) {
        return findHistory(application, kind, finishedSince, limit, image, operator, null, null);
    }

    /**
     * 同上，再多环境与触发两个条件：都精确匹配（{@code environment} / {@code trigger_note}）。
     * 加这两列之前的老记录这两列是 {@code NULL}，任何条件都匹配不到它们。
     *
     * @param environment 为空表示不限环境
     * @param trigger     为空表示不限触发方式
     */
    public List<ReleaseHistoryItem> findHistory(String application, String kind, Instant finishedSince, int limit,
                                                String image, String operator, String environment, String trigger) {
        return findHistory(application, kind, finishedSince, limit, image, operator, environment, trigger, null);
    }

    /**
     * 同上，再多一个批次条件：精确匹配 {@code batch_no}。
     * <p>
     * 走 {@code idx_release_batch (batch_no, application)} 的左前缀；加这一列之前的老记录是
     * {@code NULL}，任何批次条件都匹配不到它们——「不属于任何一批」不是「属于某一批」。
     *
     * @param batchNo 为空表示不限批次
     */
    public List<ReleaseHistoryItem> findHistory(String application, String kind, Instant finishedSince, int limit,
                                                String image, String operator, String environment, String trigger,
                                                String batchNo) {
        List<String> conditions = new ArrayList<>(8);
        List<Object> args = new ArrayList<>(9);
        if (application != null) {
            conditions.add("application = ?");
            args.add(application);
        }
        if (kind != null) {
            conditions.add("kind = ?");
            args.add(kind);
        }
        if (finishedSince != null) {
            conditions.add("finished_at >= ?");
            args.add(timestamp(finishedSince));
        }
        if (image != null) {
            conditions.add("image_tag = ?");
            args.add(image);
        }
        if (operator != null) {
            conditions.add("operator = ?");
            args.add(operator);
        }
        if (environment != null) {
            conditions.add("environment = ?");
            args.add(environment);
        }
        if (trigger != null) {
            conditions.add("trigger_note = ?");
            args.add(trigger);
        }
        if (batchNo != null) {
            conditions.add("batch_no = ?");
            args.add(batchNo);
        }
        StringBuilder sql = new StringBuilder("SELECT ").append(COLUMNS).append(" FROM release_record");
        if (!conditions.isEmpty()) {
            sql.append(" WHERE ").append(String.join(" AND ", conditions));
        }
        sql.append(" ORDER BY finished_at DESC, id DESC LIMIT ?");
        args.add(limit);
        return jdbcTemplate.query(sql.toString(), HISTORY_MAPPER, args.toArray());
    }

    /**
     * 窗口内每次发布用的镜像、revision、结论与时间，按服务与时间正序——给版本台账按镜像聚合。
     * <p>
     * 只取 {@code kind=release} 且 {@code image_tag} 非空的行：回滚的镜像是「撤回去之后跑的那版」，
     * 没记镜像的老记录归不了版本。
     *
     * @param application 为空表示所有服务
     * @param since       窗口起点（含），为空不限
     */
    public List<ReleaseVersionRun> findVersionRuns(String application, Instant since) {
        return findVersionRuns(application, since, null);
    }

    /**
     * 台账的原始行：可按服务、按环境筛（{@code null} 不过滤）。
     * <p>
     * 环境条件加在这里而不是在 Service 里过一遍：同一镜像在两个集群各发过一次时，
     * 「发过 2 次、1 次失败」是两台机器的账，混着算会把 staging 那次红记到 prod 这版头上。
     */
    public List<ReleaseVersionRun> findVersionRuns(String application, Instant since, String environment) {
        List<String> conditions = new ArrayList<>(5);
        List<Object> args = new ArrayList<>(4);
        conditions.add("kind = ?");
        args.add(ReleaseRecord.KIND_RELEASE);
        conditions.add("image_tag IS NOT NULL");
        if (since != null) {
            conditions.add("finished_at >= ?");
            args.add(timestamp(since));
        }
        if (application != null) {
            conditions.add("application = ?");
            args.add(application);
        }
        if (environment != null) {
            conditions.add("environment = ?");
            args.add(environment);
        }
        String sql = "SELECT application, image_tag, revision, smoke_ok, finished_at FROM release_record WHERE "
                + String.join(" AND ", conditions)
                + " ORDER BY application, finished_at, id";
        return jdbcTemplate.query(sql, (rs, rowNum) -> new ReleaseVersionRun(
                rs.getString("application"), rs.getString("image_tag"), rs.getString("revision"),
                rs.getBoolean("smoke_ok"), instant(rs, "finished_at")), args.toArray());
    }

    /**
     * 某一类记录的条数，按服务分组、只看窗口内。回滚行不计入发布次数，所以三类分别 sum。
     *
     * @param application 为空表示所有服务
     * @param since       窗口起点（含），为空不限
     */
    public List<ReleaseStatsItem> countByApplication(String application, Instant since) {
        return countByApplication(application, since, null);
    }

    /**
     * 同上，再按环境筛一层（staging 的红不该算进 prod 的成功率）。{@code environment} 为空不过滤；
     * 老记录这一列是 {@code NULL}，任何 {@code environment} 条件都匹配不到它们，与 history 同一口径。
     */
    public List<ReleaseStatsItem> countByApplication(String application, Instant since, String environment) {
        StringBuilder sql = new StringBuilder("SELECT application, "
                + "SUM(kind = ?) AS releases, SUM(kind = ? AND smoke_ok = 0) AS failed, "
                + "SUM(kind = ?) AS rollbacks FROM release_record");
        List<Object> args = new ArrayList<>(5);
        args.add(ReleaseRecord.KIND_RELEASE);
        args.add(ReleaseRecord.KIND_RELEASE);
        args.add(ReleaseRecord.KIND_ROLLBACK);
        List<String> conditions = new ArrayList<>(3);
        if (since != null) {
            conditions.add("finished_at >= ?");
            args.add(timestamp(since));
        }
        if (application != null) {
            conditions.add("application = ?");
            args.add(application);
        }
        if (environment != null) {
            conditions.add("environment = ?");
            args.add(environment);
        }
        if (!conditions.isEmpty()) {
            sql.append(" WHERE ").append(String.join(" AND ", conditions));
        }
        sql.append(" GROUP BY application ORDER BY application");
        // 回滚存活、reboots、成功率、最后一条都不在这条聚合里：那几项各自有各自的查询
        return jdbcTemplate.query(sql.toString(), (rs, rowNum) -> new ReleaseStatsItem(
                rs.getString("application"), rs.getInt("releases"), rs.getInt("failed"),
                rs.getInt("rollbacks"), 0, 0, null, null, 0.0d, null, true, null), args.toArray());
    }

    /**
     * 窗口内按操作人分组计数。{@code operator} 为 {@code NULL} 的记录会自成一组（{@code GROUP BY} 的天然行为），
     * 这一组就是「不知道是谁发的」——不并进任何人、也不丢。
     * <p>
     * 排序放在 SQL 里：{@code releases} 倒序让「发得最多的人」在最上面，未记录的组固定排最后
     * （{@code operator IS NULL} 当第二排序键，MySQL 里布尔值 0 先 1 后），名字正序只为次数相同时不抖。
     *
     * @param application 为空表示所有服务
     * @param since       窗口起点（含），为空不限
     */
    public List<ReleaseOperatorCount> countByOperator(String application, Instant since) {
        return countByOperator(application, since, null);
    }

    /** 同上，再按环境筛一层：只看这个集群里谁发得多、谁老红。 */
    public List<ReleaseOperatorCount> countByOperator(String application, Instant since, String environment) {
        StringBuilder sql = new StringBuilder("SELECT operator, "
                + "SUM(kind = ?) AS releases, SUM(kind = ? AND smoke_ok = 0) AS failed, "
                + "SUM(kind = ?) AS rollbacks, MAX(finished_at) AS last_finished_at FROM release_record");
        List<Object> args = new ArrayList<>(5);
        args.add(ReleaseRecord.KIND_RELEASE);
        args.add(ReleaseRecord.KIND_RELEASE);
        args.add(ReleaseRecord.KIND_ROLLBACK);
        List<String> conditions = new ArrayList<>(3);
        if (since != null) {
            conditions.add("finished_at >= ?");
            args.add(timestamp(since));
        }
        if (application != null) {
            conditions.add("application = ?");
            args.add(application);
        }
        if (environment != null) {
            conditions.add("environment = ?");
            args.add(environment);
        }
        if (!conditions.isEmpty()) {
            sql.append(" WHERE ").append(String.join(" AND ", conditions));
        }
        sql.append(" GROUP BY operator ORDER BY releases DESC, operator IS NULL, operator ASC");
        return jdbcTemplate.query(sql.toString(), (rs, rowNum) -> new ReleaseOperatorCount(
                rs.getString("operator"), rs.getInt("releases"), rs.getInt("failed"),
                rs.getInt("rollbacks"), instant(rs, "last_finished_at")), args.toArray());
    }

    /**
     * 窗口内每张回滚单，配上它撤掉的那条发布的时间点——给服务层算「那版活了多久」。
     * <p>
     * 配对用相关子查询一次做完，不在服务里扫窗口明细：「跑了 30 天才撤、窗口只有 7 天」的样本，
     * 恰恰是最值得看的那一个，扫窗口内明细会把它漏掉。条件与详情的 {@code rolledBackFrom} 同一口径
     * （同服务、id 更小的最近一条发布）；配不上时 {@code released_at} 为 {@code NULL}。
     *
     * @param application 为空表示所有服务
     * @param since       窗口起点（含），只过滤回滚单本身，配出来的发布不受限，为空不限
     */
    public List<ReleaseRollbackRun> findRollbackRuns(String application, Instant since) {
        return findRollbackRuns(application, since, null);
    }

    /**
     * 同上，再按环境筛一层。只筛回滚单本身（{@code r.environment}）：配对那一侧不加条件——
     * 老记录的 {@code environment} 是 {@code NULL}，在相关子查询里加等值条件会让「被撤那版」全配不上，
     * 存活时长整片丢；而这个数回答的是「那版活了多久」，与从哪个集群撤回无关。
     */
    public List<ReleaseRollbackRun> findRollbackRuns(String application, Instant since, String environment) {
        List<String> conditions = new ArrayList<>(3);
        List<Object> args = new ArrayList<>(3);
        conditions.add("r.kind = ?");
        args.add(ReleaseRecord.KIND_ROLLBACK);
        if (since != null) {
            conditions.add("r.finished_at >= ?");
            args.add(timestamp(since));
        }
        if (application != null) {
            conditions.add("r.application = ?");
            args.add(application);
        }
        if (environment != null) {
            conditions.add("r.environment = ?");
            args.add(environment);
        }
        String sql = "SELECT r.application, r.finished_at, p.finished_at AS released_at FROM release_record r"
                + " LEFT JOIN release_record p ON p.id = (SELECT MAX(x.id) FROM release_record x"
                + " WHERE x.application = r.application AND x.kind = 'release' AND x.id < r.id)"
                + " WHERE " + String.join(" AND ", conditions)
                + " ORDER BY r.application, r.id";
        return jdbcTemplate.query(sql, (rs, rowNum) -> new ReleaseRollbackRun(rs.getString("application"),
                instant(rs, "finished_at"), instant(rs, "released_at")), args.toArray());
    }

    /**
     * 窗口内每次发布用的镜像，按服务与时间正序——给服务层数「相邻两次是不是同一个镜像」。
     * <p>
     * 只取 {@code kind=release} 且 {@code image_tag} 非空的行：回滚的镜像是「撤回去的那版」，
     * 两条都没记镜像也不代表同一个镜像。
     *
     * @param application 为空表示所有服务
     * @param since       窗口起点（含），为空不限
     */
    public List<ReleaseImageRun> findImageRuns(String application, Instant since) {
        return findImageRuns(application, since, null);
    }

    /** 同上，再按环境筛一层：只在同一个集群里比「相邻两次是不是同一个镜像」。 */
    public List<ReleaseImageRun> findImageRuns(String application, Instant since, String environment) {
        List<String> conditions = new ArrayList<>(4);
        List<Object> args = new ArrayList<>(4);
        conditions.add("kind = ?");
        args.add(ReleaseRecord.KIND_RELEASE);
        conditions.add("image_tag IS NOT NULL");
        if (since != null) {
            conditions.add("finished_at >= ?");
            args.add(timestamp(since));
        }
        if (application != null) {
            conditions.add("application = ?");
            args.add(application);
        }
        if (environment != null) {
            conditions.add("environment = ?");
            args.add(environment);
        }
        String sql = "SELECT application, image_tag FROM release_record WHERE "
                + String.join(" AND ", conditions)
                + " ORDER BY application, finished_at, id";
        return jdbcTemplate.query(sql, (rs, rowNum) -> new ReleaseImageRun(
                rs.getString("application"), rs.getString("image_tag")), args.toArray());
    }

    /**
     * 窗口内每个服务最后一条记录（发布或回滚），按时间倒序取每条服务的首次出现。
     * <p>
     * 次数是大盘、这一条是「现在什么状态」；两条语句在服务层按 application 合并。
     *
     * @param application 为空表示所有服务
     * @param since       窗口起点（含），为空不限
     */
    public List<ReleaseRecord> findLatestInWindow(String application, Instant since) {
        return findLatestInWindow(application, since, null);
    }

    /** 同上，再按环境筛一层：「最后一条什么性质」要按集群各算各的。 */
    public List<ReleaseRecord> findLatestInWindow(String application, Instant since, String environment) {
        StringBuilder sql = new StringBuilder("SELECT ").append(COLUMNS).append(" FROM release_record");
        List<Object> args = new ArrayList<>(3);
        List<String> conditions = new ArrayList<>(3);
        if (since != null) {
            conditions.add("finished_at >= ?");
            args.add(timestamp(since));
        }
        if (application != null) {
            conditions.add("application = ?");
            args.add(application);
        }
        if (environment != null) {
            conditions.add("environment = ?");
            args.add(environment);
        }
        if (!conditions.isEmpty()) {
            sql.append(" WHERE ").append(String.join(" AND ", conditions));
        }
        sql.append(" ORDER BY finished_at DESC, id DESC");
        return jdbcTemplate.query(sql.toString(), ROW_MAPPER, args.toArray());
    }

    /**
     * 每个服务某类记录最近一条，供进程重启后回填 Gauge。
     *
     * @param kind 记录类型：发布与回滚各有各的 Gauge，不能混着回填
     */
    public List<ReleaseRecord> findLatestPerApplication(String kind) {
        return jdbcTemplate.query("SELECT " + COLUMNS + " FROM release_record WHERE id IN "
                + "(SELECT MAX(id) FROM release_record WHERE kind = ? GROUP BY application)", ROW_MAPPER, kind);
    }

    /**
     * 容量读数：每个服务多少行、其中超期多少行、最老/最新一条各是哪天。
     * <p>
     * {@code pinned} 与 {@code wouldDelete} 不在这里算——那是「清理时留最新一条」的策略，
     * 归服务层，SQL 只管数行。
     *
     * @param application 为空表示所有服务
     * @param cutoff      超期分界：finished_at 早于它的算超期
     */
    /**
     * 一次扫表算多个窗口：每行给 {@code older[i]}（第 i 个 cutoff 之前的行数）与该服务最新一条时间。
     * <p>
     * 四个窗口用条件聚合一条 SQL 算完——循环调四次 {@link #summarize} 会扫四遍表，而且四次之间
     * {@code Instant.now()} 有毫秒差，跨档数字可能不单调。
     *
     * @param application 服务名，null 表示全部
     * @param cutoffs     各档截止时刻，顺序即返回的 older 下标顺序
     * @return 每个服务一行，按服务名排序
     */
    public List<ReleaseRetentionTierRow> summarizeTiers(String application, List<Instant> cutoffs) {
        StringBuilder sql = new StringBuilder("SELECT application, COUNT(*) AS total");
        for (int i = 0; i < cutoffs.size(); i++) {
            sql.append(", SUM(finished_at < ?) AS older").append(i);
        }
        sql.append(", MAX(finished_at) AS newest FROM release_record");
        List<Object> args = new ArrayList<>(cutoffs.size() + 1);
        for (Instant cutoff : cutoffs) {
            args.add(timestamp(cutoff));
        }
        if (application != null) {
            sql.append(" WHERE application = ?");
            args.add(application);
        }
        sql.append(" GROUP BY application ORDER BY application");
        int tiers = cutoffs.size();
        return jdbcTemplate.query(sql.toString(), (rs, rowNum) -> {
            int[] older = new int[tiers];
            for (int i = 0; i < tiers; i++) {
                older[i] = rs.getInt("older" + i);
            }
            return new ReleaseRetentionTierRow(rs.getString("application"), rs.getInt("total"), older,
                    instant(rs, "newest"));
        }, args.toArray());
    }

    public List<ReleaseRetentionItem> summarize(String application, Instant cutoff) {
        StringBuilder sql = new StringBuilder("SELECT application, COUNT(*) AS total, "
                + "SUM(finished_at < ?) AS older, MIN(finished_at) AS oldest, MAX(finished_at) AS newest "
                + "FROM release_record");
        List<Object> args = new ArrayList<>(2);
        args.add(timestamp(cutoff));
        if (application != null) {
            sql.append(" WHERE application = ?");
            args.add(application);
        }
        sql.append(" GROUP BY application ORDER BY application");
        return jdbcTemplate.query(sql.toString(), (rs, rowNum) -> new ReleaseRetentionItem(
                rs.getString("application"), rs.getInt("total"), rs.getInt("older"), 0,
                instant(rs, "oldest"), instant(rs, "newest"), false), args.toArray());
    }

    /**
     * 删掉超期行，但每个服务的最新一条永远留着（{@code /release/last} 与重启后回填 Gauge 都靠它）。
     * <p>
     * 子查询外面再套一层派生表：MySQL 不允许在 DELETE 的子查询里直接引用同一张表。
     *
     * @param application 为空表示所有服务
     * @param cutoff      只删 finished_at 早于它的行
     * @return 实际删除行数（以 JDBC 影响行数为准，不信预演那个数）
     */
    public int deleteOlderThan(String application, Instant cutoff) {
        String sql = "DELETE FROM release_record WHERE finished_at < ? AND id NOT IN "
                + "(SELECT id FROM (SELECT MAX(id) AS id FROM release_record GROUP BY application) keep)"
                + (application == null ? "" : " AND application = ?");
        return application == null
                ? jdbcTemplate.update(sql, timestamp(cutoff))
                : jdbcTemplate.update(sql, timestamp(cutoff), application);
    }

    /**
     * 清理会删/已删的那段记录的时间范围，条件与 {@link #deleteOlderThan} 完全一致（同样钉住每个服务最新一条）。
     * <p>
     * 必须在删除<b>之前</b>问：删完就查不到了。预演时问一次，得到的就是「将会删掉哪段」。
     *
     * @param application 为空表示所有服务
     * @param cutoff      只算 finished_at 早于它的行
     */
    public ReleaseRetentionRemoved removedRange(String application, Instant cutoff) {
        String sql = "SELECT MIN(finished_at) AS oldest, MAX(finished_at) AS newest FROM release_record "
                + "WHERE finished_at < ? AND id NOT IN "
                + "(SELECT id FROM (SELECT MAX(id) AS id FROM release_record GROUP BY application) keep)"
                + (application == null ? "" : " AND application = ?");
        RowMapper<ReleaseRetentionRemoved> mapper = (rs, rowNum) -> new ReleaseRetentionRemoved(
                instant(rs, "oldest"), instant(rs, "newest"));
        return application == null
                ? jdbcTemplate.queryForObject(sql, mapper, timestamp(cutoff))
                : jdbcTemplate.queryForObject(sql, mapper, timestamp(cutoff), application);
    }

    private static ReleaseRecord toRecord(ResultSet rs, int rowNum) throws SQLException {
        return new ReleaseRecord(rs.getLong("id"), rs.getString("application"), rs.getString("kind"),
                instant(rs, "started_at"),
                instant(rs, "finished_at"), rs.getBoolean("smoke_ok"), rs.getString("request_no"),
                rs.getString("order_id"), rs.getInt("passed"), rs.getInt("failed"),
                rs.getString("ticket_path"), rs.getString("image_tag"), rs.getString("revision"),
                rs.getString("operator"), rs.getString("environment"), rs.getString("trigger_note"),
                instant(rs, "received_at"));
    }

    private static ReleaseRecordDetail toDetail(ResultSet rs, int rowNum) throws SQLException {
        // 回滚关联不在这里填：一条 SQL 填不出来，由服务层按需再查一次
        return new ReleaseRecordDetail(rs.getLong("id"), rs.getString("application"), rs.getString("kind"),
                instant(rs, "started_at"), instant(rs, "finished_at"), rs.getBoolean("smoke_ok"), rs.getString("request_no"),
                rs.getString("order_id"), rs.getInt("passed"), rs.getInt("failed"),
                rs.getString("ticket_path"), rs.getString("image_tag"), rs.getString("revision"),
                rs.getString("operator"), rs.getString("environment"), rs.getString("trigger_note"),
                instant(rs, "received_at"), null, null, rs.getString("report_json"));
    }

    private static ReleaseHistoryItem toHistoryItem(ResultSet rs, int rowNum) throws SQLException {
        return new ReleaseHistoryItem(rs.getLong("id"), rs.getString("application"), rs.getString("kind"),
                instant(rs, "finished_at"), rs.getBoolean("smoke_ok"), rs.getString("request_no"), rs.getString("order_id"),
                rs.getInt("passed"), rs.getInt("failed"), rs.getString("ticket_path"),
                rs.getString("image_tag"), rs.getString("revision"), rs.getString("operator"),
                rs.getString("environment"), rs.getString("trigger_note"), instant(rs, "received_at"),
                rs.getString("batch_no"));
    }

    private static Timestamp timestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
