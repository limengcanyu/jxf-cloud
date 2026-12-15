package com.spring.cloud.alert.service.release;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONException;
import com.alibaba.fastjson2.JSONObject;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 发布记录：接收冒烟报告、校验、落库、回写指标；给面板与交接提供「最近一次发布」。
 */
@Service
public class ReleaseReportService {

    static final int MAX_APPLICATION_LENGTH = 128;

    /** 报告只装断言文本，64 KB 足够；不设上限等于开了个免鉴权的大字段写入点。 */
    static final int MAX_REPORT_BYTES = 64 * 1024;

    /** 历史默认一页 10 条：够看清「连着几次红」，又不至于一屏翻不完。 */
    static final int DEFAULT_HISTORY_LIMIT = 10;

    /** 上限 50：再大就是拿这个接口当导出用，该去查库了。 */
    static final int MAX_HISTORY_LIMIT = 50;

    /** 时间窗上限 30 天：表只追加不清理，再往前翻就是拿在线接口当归档查询。 */
    static final int MAX_HISTORY_SINCE_HOURS = 720;

    /** 统计默认看 7 天：一次迭代的典型长度，够看出「这周发版顺不顺」。 */
    static final int DEFAULT_STATS_DAYS = 7;

    /** 统计窗口上限 30 天，和 /release/history 的 sinceHours 上限同一条线。 */
    static final int MAX_STATS_DAYS = 30;

    /** 发布单路径只存指针，512 字符足够放下构建机上的绝对路径。 */
    static final int MAX_TICKET_PATH_LENGTH = 512;

    /** 回滚目标版本（revision 号或镜像 tag），128 字符够长；超了就是塞了别的什么东西。 */
    static final int MAX_ROLLED_BACK_TO_LENGTH = 128;

    private static final Pattern APPLICATION_PATTERN = Pattern.compile("[A-Za-z0-9._-]+");

    /** 路径里出现换行/制表符只可能是拼错或注入，直接拒。 */
    private static final Pattern CONTROL_CHAR_PATTERN = Pattern.compile("[\\p{Cntrl}]");

    private final ReleaseReportRepository repository;

    private final ReleaseReportMetrics metrics;

    public ReleaseReportService(ReleaseReportRepository repository, ReleaseReportMetrics metrics) {
        this.repository = repository;
        this.metrics = metrics;
    }

    /**
     * @param ticketPath 发布单路径，可空；alert-service 与构建机不同机，所以不校验文件是否存在
     */
    public ReleaseRecord record(String application, String ticketPath, String body) {
        String app = requireApplication(application);
        String ticket = optionalTicketPath(ticketPath);
        if (body == null || body.isBlank()) {
            throw new ReleaseReportException("400", "请求体不能为空：应为 smoke.sh --report 输出的 JSON");
        }
        if (body.getBytes(StandardCharsets.UTF_8).length > MAX_REPORT_BYTES) {
            throw new ReleaseReportException("400", "报告超过 " + MAX_REPORT_BYTES + " 字节");
        }
        SmokeReport report = parse(body);
        if (report.ok() == null) {
            throw new ReleaseReportException("400", "报告缺 ok：无法判断这次发布过没过");
        }
        if (report.assertions() == null || report.assertions().failed() == null) {
            throw new ReleaseReportException("400", "报告缺 assertions.failed");
        }
        Instant finishedAt = requireInstant(report.finishedAt(), "finishedAt");
        Instant startedAt = optionalInstant(report.startedAt(), "startedAt");
        int failed = Math.max(0, report.assertions().failed());
        int passed = report.assertions().passed() == null ? 0 : Math.max(0, report.assertions().passed());

        ReleaseRecordWrite write = new ReleaseRecordWrite(app, ReleaseRecord.KIND_RELEASE, startedAt, finishedAt,
                report.ok(), trim(report.requestNo()), trim(report.orderId()), passed, failed, ticket, body,
                Instant.now());
        repository.insert(write);
        ReleaseRecord record = new ReleaseRecord(app, ReleaseRecord.KIND_RELEASE, startedAt, finishedAt,
                report.ok(), write.requestNo(), write.orderId(), passed, failed, ticket, write.receivedAt());
        metrics.record(record);
        return record;
    }

    /**
     * 回滚收尾记录：只回答「谁在什么时候把哪个版本撤了、回滚单在哪」，不带冒烟、不带断言。
     * <p>
     * 落库之后它会把 {@code athena_release_rollback_timestamp} 推到当前时间，
     * 于是「冒烟红了半小时还没人撤」那条告警自动停——但 {@code smoke_ok} 不动，
     * 「最近一次发布仍是坏的」由 {@code AthenaReleaseSmokeFailed} 继续压着，逼着再发一版。
     *
     * @param ticketPath   回滚单路径，可空
     * @param rolledBackTo 回滚到的版本（revision 号或镜像 tag），可空
     */
    public ReleaseRecord recordRollback(String application, String ticketPath, String rolledBackTo) {
        String app = requireApplication(application);
        String ticket = optionalTicketPath(ticketPath);
        String revision = optionalRevision(rolledBackTo);
        Instant finishedAt = Instant.now();
        JSONObject payload = new JSONObject();
        payload.put("kind", ReleaseRecord.KIND_ROLLBACK);
        if (revision != null) {
            payload.put("rolledBackTo", revision);
        }
        String body = payload.toJSONString();
        ReleaseRecordWrite write = new ReleaseRecordWrite(app, ReleaseRecord.KIND_ROLLBACK, null, finishedAt, true,
                null, null, 0, 0, ticket, body, finishedAt);
        repository.insert(write);
        ReleaseRecord record = new ReleaseRecord(app, ReleaseRecord.KIND_ROLLBACK, null, finishedAt, true,
                null, null, 0, 0, ticket, write.receivedAt());
        metrics.record(record);
        return record;
    }

    /**
     * @param application 为空取全局最近一条
     */
    public ReleaseRecordDetail latest(String application) {
        String app = trim(application);
        if (app != null) {
            requireApplication(app);
        }
        return repository.findLatestDetail(app)
                .orElseThrow(() -> new ReleaseReportException("404", "还没有发布记录"));
    }

    /**
     * 历史摘要，倒序。
     *
     * @param application 为空取所有服务混排
     * @param limit       默认 {@value #DEFAULT_HISTORY_LIMIT}，上限 {@value #MAX_HISTORY_LIMIT}；
     *                    非正数按默认值处理（和 /alert/events 一致，不报错）
     * @param kind        只看某一类：{@code release} / {@code rollback}，为空两类都要；
     *                    拼错直接 400——静默当成「全都要」会让人以为没回滚过
     * @param sinceHours  只看最近 N 小时（含端点），上限 {@value #MAX_HISTORY_SINCE_HOURS}；
     *                    为空或非正数不限
     */
    public List<ReleaseHistoryItem> history(String application, Integer limit, String kind, Integer sinceHours) {
        String app = trim(application);
        if (app != null) {
            requireApplication(app);
        }
        return repository.findHistory(app, optionalKind(kind), cutoff(sinceHours), clamp(limit));
    }

    /**
     * 一段时间的发布统计：按服务给出「发了几次 / 红了几次 / 撤了几次 / 成功率 / 最后一条什么性质」。
     * <p>
     * 次数走一条聚合语句、「最后一条」走一条明细语句，在内存里按服务名合并——
     * 都比把它们塞进一条带窗口函数或相关子查询的 SQL 好读；记录量是「每次发布一行」，不是业务流水。
     *
     * @param application 为空取所有服务
     * @param days        窗口天数，默认 {@value #DEFAULT_STATS_DAYS}、上限 {@value #MAX_STATS_DAYS}；
     *                    非正数按默认值处理
     */
    public List<ReleaseStatsItem> stats(String application, Integer days) {
        String app = trim(application);
        if (app != null) {
            requireApplication(app);
        }
        Instant since = Instant.now().minus(Duration.ofDays(clampDays(days)));
        List<ReleaseStatsItem> counts = repository.countByApplication(app, since);
        Map<String, ReleaseRecord> latest = new HashMap<>(counts.size() * 2);
        for (ReleaseRecord record : repository.findLatestInWindow(app, since)) {
            latest.putIfAbsent(record.application(), record);
        }
        List<ReleaseStatsItem> rows = new ArrayList<>(counts.size());
        for (ReleaseStatsItem count : counts) {
            ReleaseRecord last = latest.get(count.application());
            rows.add(new ReleaseStatsItem(count.application(), count.releases(), count.failed(),
                    count.rollbacks(), successRate(count.releases(), count.failed()),
                    last == null ? null : last.finishedAt(),
                    last == null || last.ok(),
                    last == null ? null : last.kind()));
        }
        return rows;
    }

    static int clampDays(Integer days) {
        if (days == null || days <= 0) {
            return DEFAULT_STATS_DAYS;
        }
        return Math.min(days, MAX_STATS_DAYS);
    }

    /** 成功率只给两位小数：再精确也只是「大概顺不顺」的读数。没有发布时为 0，不是 1。 */
    static double successRate(int releases, int failed) {
        if (releases <= 0) {
            return 0.0d;
        }
        return Math.round((releases - failed) * 100.0d / releases) / 100.0d;
    }

    static int clamp(Integer limit) {
        if (limit == null || limit <= 0) {
            return DEFAULT_HISTORY_LIMIT;
        }
        return Math.min(limit, MAX_HISTORY_LIMIT);
    }

    /**
     * 时间窗换算成截止时刻。非正数当作不限，超上限夹到 30 天——和 limit 一个口径：
     * 取值超出范围是「要得太多」，夹一下继续查比直接 400 更有用。
     */
    static Instant cutoff(Integer sinceHours) {
        if (sinceHours == null || sinceHours <= 0) {
            return null;
        }
        return Instant.now().minus(sinceHours > MAX_HISTORY_SINCE_HOURS
                ? Duration.ofHours(MAX_HISTORY_SINCE_HOURS)
                : Duration.ofHours(sinceHours));
    }

    private static String optionalKind(String kind) {
        String value = trim(kind);
        if (value == null) {
            return null;
        }
        String normalized = value.toLowerCase(Locale.ROOT);
        if (!ReleaseRecord.KIND_RELEASE.equals(normalized) && !ReleaseRecord.KIND_ROLLBACK.equals(normalized)) {
            throw new ReleaseReportException("400", "kind 只接受 " + ReleaseRecord.KIND_RELEASE + " 或 "
                    + ReleaseRecord.KIND_ROLLBACK + "（不传取全部）：" + value);
        }
        return normalized;
    }

    private String requireApplication(String application) {
        String app = trim(application);
        if (app == null) {
            throw new ReleaseReportException("400", "缺 application（服务名，同时是 metric 标签）");
        }
        if (app.length() > MAX_APPLICATION_LENGTH) {
            throw new ReleaseReportException("400", "application 超过 " + MAX_APPLICATION_LENGTH + " 字符");
        }
        if (!APPLICATION_PATTERN.matcher(app).matches()) {
            throw new ReleaseReportException("400", "application 只接受字母数字和 ._-：" + app);
        }
        return app;
    }

    private static String optionalTicketPath(String ticketPath) {
        String path = trim(ticketPath);
        if (path == null) {
            return null;
        }
        if (path.length() > MAX_TICKET_PATH_LENGTH) {
            throw new ReleaseReportException("400", "ticketPath 超过 " + MAX_TICKET_PATH_LENGTH + " 字符");
        }
        if (CONTROL_CHAR_PATTERN.matcher(path).find()) {
            throw new ReleaseReportException("400", "ticketPath 不允许控制字符（换行、制表符等）");
        }
        return path;
    }

    private static String optionalRevision(String rolledBackTo) {
        String value = trim(rolledBackTo);
        if (value == null) {
            return null;
        }
        if (value.length() > MAX_ROLLED_BACK_TO_LENGTH) {
            throw new ReleaseReportException("400", "rolledBackTo 超过 " + MAX_ROLLED_BACK_TO_LENGTH + " 字符");
        }
        if (CONTROL_CHAR_PATTERN.matcher(value).find()) {
            throw new ReleaseReportException("400", "rolledBackTo 不允许控制字符（换行、制表符等）");
        }
        return value;
    }

    /**
     * 用模块里已有的 fastjson2 解析：Boot 4 自动装配的是 Jackson 3，再引一套 Jackson 2 的 ObjectMapper
     * 只会多一个要维护的依赖。
     */
    private SmokeReport parse(String body) {
        try {
            SmokeReport report = JSON.parseObject(body, SmokeReport.class);
            if (report == null) {
                throw new ReleaseReportException("400", "报告是空 JSON");
            }
            return report;
        } catch (JSONException e) {
            throw new ReleaseReportException("400", "报告不是合法 JSON：" + e.getMessage());
        }
    }

    private static Instant requireInstant(String value, String field) {
        String text = trim(value);
        if (text == null) {
            throw new ReleaseReportException("400", "报告缺 " + field);
        }
        try {
            return Instant.parse(text);
        } catch (DateTimeParseException e) {
            throw new ReleaseReportException("400", field + " 要 ISO-8601（如 2026-12-13T12:00:00Z）：" + text);
        }
    }

    private static Instant optionalInstant(String value, String field) {
        String text = trim(value);
        return text == null ? null : requireInstant(text, field);
    }

    private static String trim(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
