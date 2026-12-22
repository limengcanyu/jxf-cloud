package com.spring.cloud.alert.service.release;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONException;
import com.alibaba.fastjson2.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 发布记录：接收冒烟报告、校验、落库、回写指标；给面板与交接提供「最近一次发布」。
 */
@Slf4j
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

    /** 按小时给窗口时的上限：720 小时 = 30 天，与 {@link #MAX_STATS_DAYS} 对齐，不给两个参数留出不一致的上限。 */
    static final int MAX_STATS_HOURS = 720;

    /** 清理默认看 90 天：历史与统计的窗口都封在 30 天，再往前就是纯占空间的数据。 */
    static final int DEFAULT_RETENTION_DAYS = 90;

    /** 保留下限 30 天：参数取小了就是「删掉上个迭代的证据」，宁可直接 400 让人重敲。 */
    static final int MIN_RETENTION_DAYS = 30;

    /** 上限 10 年：再往大没有意义，夹一下比报错更有用。 */
    static final int MAX_RETENTION_DAYS = 3650;

    /** 发布单路径只存指针，512 字符足够放下构建机上的绝对路径。 */
    static final int MAX_TICKET_PATH_LENGTH = 512;

    /** 回滚目标版本（revision 号或镜像 tag），128 字符够长；超了就是塞了别的什么东西。 */
    static final int MAX_ROLLED_BACK_TO_LENGTH = 128;

    /** 镜像串可能自带 registry、digest（{@code repo:tag@sha256:…}），512 字符留足余量。 */
    static final int MAX_IMAGE_LENGTH = 512;

    /** deployment revision 就是个递增整数，64 字符只是防呆。 */
    static final int MAX_REVISION_LENGTH = 64;

    /** 操作人上限：等于 {@code operator VARCHAR(128)} 的列宽，超了就是 Data too long。 */
    static final int MAX_OPERATOR_LENGTH = 128;

    /** 环境上限：等于 {@code environment VARCHAR(120)} 的列宽——超一位就是 MySQL 的 Data too long。 */
    static final int MAX_ENVIRONMENT_LENGTH = 120;

    /** 触发说明上限：等于 {@code trigger_note VARCHAR(200)} 的列宽（脚本侧还会先截到 120）。 */
    static final int MAX_TRIGGER_LENGTH = 200;

    /** 变更单号：够装 CHG-20261222-01 这类，也够长一点的上线单号；比这长就说明拿错字段了。 */
    static final int MAX_BATCH_NO_LENGTH = 64;

    /** 一批最多 20 个服务，与脚本侧 {@code --batch} / {@code --services} 同一个上限。 */
    static final int MAX_BATCH_APPLICATIONS = 20;

    /** 请求号上限：等于 {@code request_no VARCHAR(128)} 的列宽，写入与查询共用这一档。 */
    static final int MAX_REQUEST_NO_LENGTH = 128;

    /** 订单号上限：等于 {@code order_id VARCHAR(64)} 的列宽——它没有查询入口，但照样进列。 */
    static final int MAX_ORDER_ID_LENGTH = 64;

    /** 留存视图的参考档位：窗口调成这样，各能清掉多少——固定四档，不跟请求里的 olderThanDays 走。 */
    private static final int[] RETENTION_TIER_DAYS = {30, 90, 180, 365};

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
     * 不传镜像/revision 时的口径：两列落 {@code null}，和加这两个字段之前完全一样（老调用方不受影响）。
     */
    public ReleaseRecord record(String application, String ticketPath, String body) {
        return record(application, ticketPath, null, null, null, body);
    }

    /**
     * 带了镜像/revision、没带操作人：老调用方（以及只关心镜像的调用方）走这里。
     */
    public ReleaseRecord record(String application, String ticketPath, String imageTag, String revision,
                                String body) {
        return record(application, ticketPath, imageTag, revision, null, body);
    }

    /**
     * @param ticketPath 发布单路径，可空；alert-service 与构建机不同机，所以不校验文件是否存在
     * @param imageTag   这次发布实际运行的镜像，可空（老调用方不知道这一项，不因此拒收）
     * @param revision   这次发布的 deployment revision，可空
     * @param operator   发版的人，可空；release.sh 解析不出名字时不传，留空比存「未知」诚实
     */
    public ReleaseRecord record(String application, String ticketPath, String imageTag, String revision,
                                String operator, String body) {
        return record(application, ticketPath, imageTag, revision, operator, null, null, body);
    }

    /**
     * @param environment 发布所在的集群（kubectl context 名），可空；不传与老调用方完全一样
     * @param trigger     这次是怎么发起的（CI pipeline / cron / 一条命令），可空
     * @see #record(String, String, String, String, String, String)
     */
    public ReleaseRecord record(String application, String ticketPath, String imageTag, String revision,
                                String operator, String environment, String trigger, String body) {
        return record(application, ticketPath, imageTag, revision, operator, environment, trigger, null, body);
    }

    /**
     * @param batchNo 同一次上线的变更单号（{@code release.sh --batch-no}），可空：
     *                不给就落 {@code NULL}，与加这一列之前完全一样
     */
    public ReleaseRecord record(String application, String ticketPath, String imageTag, String revision,
                                String operator, String environment, String trigger, String batchNo,
                                String body) {
        String app = requireApplication(application);
        String ticket = optionalTicketPath(ticketPath);
        String image = optionalImage(imageTag);
        String rev = optionalRevisionField(revision);
        String op = optionalOperator(operator);
        String env = optionalEnvironment(environment);
        String trg = optionalTrigger(trigger);
        String batch = optionalBatchNo(batchNo);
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

        // 这两个只来自报告体，是唯一没卡过的字段：超一位就是 MySQL 的 Data too long → 500，
        // 脚本只看到「上传失败」，不知道该删哪个字段。按列宽在入口拦住，错因才落在调用方身上。
        String requestNo = optionalRequestNo(report.requestNo());
        String orderId = optionalOrderId(report.orderId());
        ReleaseRecordWrite write = new ReleaseRecordWrite(app, ReleaseRecord.KIND_RELEASE, startedAt, finishedAt,
                report.ok(), requestNo, orderId, passed, failed, ticket, image, rev, op, env, trg, batch,
                body, Instant.now());
        long id = repository.insert(write);
        ReleaseRecord record = new ReleaseRecord(id, app, ReleaseRecord.KIND_RELEASE, startedAt, finishedAt,
                report.ok(), requestNo, orderId, passed, failed, ticket, image, rev, op, env, trg,
                write.receivedAt());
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
     * 不传镜像/revision 时的口径同 {@link #record(String, String, String)}。
     */
    public ReleaseRecord recordRollback(String application, String ticketPath, String rolledBackTo) {
        return recordRollback(application, ticketPath, rolledBackTo, null, null, null);
    }

    /**
     * @param ticketPath   回滚单路径，可空
     * @param rolledBackTo 回滚到的版本（revision 号或镜像 tag），可空
     * @param imageTag     回滚后实际运行的镜像，可空
     * @param newRevision  回滚后的 deployment revision（不是 rolledBackTo：一个回答「现在是第几次」，
     *                     一个回答「撤回到了哪一版」），可空
     */
    public ReleaseRecord recordRollback(String application, String ticketPath, String rolledBackTo, String imageTag,
                                        String newRevision) {
        return recordRollback(application, ticketPath, rolledBackTo, imageTag, newRevision, null);
    }

    /**
     * @param operator 回滚的人，可空；口径同 {@link #record(String, String, String, String, String, String)}
     */
    public ReleaseRecord recordRollback(String application, String ticketPath, String rolledBackTo, String imageTag,
                                        String newRevision, String operator) {
        return recordRollback(application, ticketPath, rolledBackTo, imageTag, newRevision, operator, null, null);
    }

    /**
     * @param environment 回滚所在集群，可空
     * @param trigger     这次回滚是怎么发起的，可空
     * @see #recordRollback(String, String, String, String, String, String)
     */
    public ReleaseRecord recordRollback(String application, String ticketPath, String rolledBackTo, String imageTag,
                                        String newRevision, String operator, String environment, String trigger) {
        String app = requireApplication(application);
        String ticket = optionalTicketPath(ticketPath);
        String rolledBackToValue = optionalRevision(rolledBackTo);
        String image = optionalImage(imageTag);
        String rev = optionalRevisionField(newRevision);
        String op = optionalOperator(operator);
        String env = optionalEnvironment(environment);
        String trg = optionalTrigger(trigger);
        Instant finishedAt = Instant.now();
        JSONObject payload = new JSONObject();
        payload.put("kind", ReleaseRecord.KIND_ROLLBACK);
        if (rolledBackToValue != null) {
            payload.put("rolledBackTo", rolledBackToValue);
        }
        String body = payload.toJSONString();
        // 回滚不记批次：撤一个服务跟「这批齐不齐」没关系
        ReleaseRecordWrite write = new ReleaseRecordWrite(app, ReleaseRecord.KIND_ROLLBACK, null, finishedAt, true,
                null, null, 0, 0, ticket, image, rev, op, env, trg, null, body, finishedAt);
        long id = repository.insert(write);
        ReleaseRecord record = new ReleaseRecord(id, app, ReleaseRecord.KIND_ROLLBACK, null, finishedAt, true,
                null, null, 0, 0, ticket, image, rev, op, env, trg, write.receivedAt());
        metrics.record(record);
        // 「撤的是哪一版」查一次，快速回滚与回滚跨度都用它：两次查同一行只是多一次往返
        Optional<ReleaseRollbackSource> released = repository.findReleaseBefore(app, id);
        // 「发出去多久就被撤」是回滚单才有的信息：它撤掉的那版发布，与详情、统计用同一个口径
        metrics.recordFastRollback(record, released.map(ReleaseRollbackSource::finishedAt).orElse(null));
        // 「滚到一个台账里没发过的版本」也要有人知道：判定与告警都在指标层，这里只把目标版本递过去
        metrics.checkRollbackTarget(record, rolledBackToValue);
        // 「一次退了好几个版本」同样只在指标层判定：位次算法与 /release/rollback-targets 是同一套
        metrics.checkRollbackSpan(record, released.orElse(null), rolledBackToValue);
        return record;
    }

    /**
     * @param application 为空取全局最近一条
     */
    public ReleaseRecordDetail latest(String application) {
        return latest(application, null);
    }

    /**
     * 同上，再按环境筛一层：这个地址只用在发布单的「报告原文」上（回执没带主键时的退路），
     * 不分环境就会把 staging 的单子指到 prod 那条记录上——点开是别人的报告，等于没链接。
     * <p>
     * 筛完查不到就 404（不是「退回全局最近一条」）：宁可让人知道自己这台机器没有记录，
     * 也不要给一份别的集群的报告。
     *
     * @param environment 只看这个集群，可空；精确匹配，校验口径与上报的 {@code environment} 相同
     */
    public ReleaseRecordDetail latest(String application, String environment) {
        String app = trim(application);
        if (app != null) {
            requireApplication(app);
        }
        return withRollbackLinks(repository.findLatestDetail(app, optionalEnvironment(environment))
                .orElseThrow(() -> new ReleaseReportException("404", "还没有发布记录")));
    }

    /**
     * 按 id 取一条完整记录（含报告原文）。
     * <p>
     * 缺 id 与 id 非正数都算调用方写错（400），只有「查不到」才是 404——
     * 两个码混在一起，调用方分不清是自己漏参数还是记录被清理了。
     *
     * @param id 自增主键；{@code null} 或 {@code <=0} 直接拒
     */
    public ReleaseRecordDetail detail(Long id) {
        return detail(id, null);
    }

    /**
     * 按 id 或 requestNo 取一条完整记录，两者**二选一**。
     * <p>
     * 同时给等于让服务端猜（两个坐标可能命中不同的行）；都不给则是调用方漏了参数。
     * 「你没给对参数」一律 400，「按给了的坐标查不到」才是 404。
     *
     * @param id        自增主键，可空
     * @param requestNo 冒烟请求号，可空；空白当没给
     */
    public ReleaseRecordDetail detail(Long id, String requestNo) {
        String no = optionalRequestNo(requestNo);
        if (id != null && no != null) {
            throw new ReleaseReportException("400", "id 与 requestNo 只能给一个");
        }
        if (id == null && no == null) {
            throw new ReleaseReportException("400", "id 或 requestNo 至少给一个");
        }
        if (id == null) {
            return withRollbackLinks(repository.findDetailByRequestNo(no)
                    .orElseThrow(() -> new ReleaseReportException("404", "没有这个 requestNo 的发布记录")));
        }
        if (id <= 0) {
            throw new ReleaseReportException("400", "id 必须是正整数");
        }
        return withRollbackLinks(repository.findDetailById(id)
                .orElseThrow(() -> new ReleaseReportException("404", "没有这条发布记录")));
    }

    /**
     * 给详情补上两侧的回滚关联：发布 →「后来被哪张回滚单滚掉了」，回滚 →「撤的是哪一版」。
     * <p>
     * 各查各的：发布记录不查「它撤了谁」，回滚记录不查「谁滚了它」，多查一次都是白跑。
     * 查不到就是没有（没被回滚过 / 之前一版都没发过），不报错也不填默认值。
     */
    private ReleaseRecordDetail withRollbackLinks(ReleaseRecordDetail detail) {
        if (ReleaseRecord.KIND_RELEASE.equals(detail.kind())) {
            return detail.withRolledBackBy(
                    repository.findRollbackAfter(detail.application(), detail.id()).orElse(null));
        }
        if (ReleaseRecord.KIND_ROLLBACK.equals(detail.kind())) {
            return detail.withRolledBackFrom(
                    repository.findReleaseBefore(detail.application(), detail.id()).orElse(null));
        }
        return detail;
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
        return history(application, limit, kind, sinceHours, null);
    }

    /**
     * 历史摘要，倒序（可按镜像再筛一层）。
     *
     * @param image 只看这个镜像的记录，可空；精确匹配、大小写敏感，校验口径与上报的 {@code image} 相同
     *              （≤{@value #MAX_IMAGE_LENGTH}、拒控制字符）。加这一列之前的老记录是 {@code NULL}，
     *              任何镜像条件都匹配不到它们
     * @see #history(String, Integer, String, Integer)
     */
    public List<ReleaseHistoryItem> history(String application, Integer limit, String kind, Integer sinceHours,
                                           String image) {
        return history(application, limit, kind, sinceHours, image, null);
    }

    /**
     * 历史摘要，倒序（可按镜像、再按操作人各筛一层）。
     *
     * @param operator 只看这个人发的记录，可空；精确匹配、大小写敏感，校验口径与上报的 {@code operator} 相同
     *                 （≤{@value #MAX_OPERATOR_LENGTH}、拒控制字符）。加这一列之前的老记录是 {@code NULL}，
     *                 任何操作人条件都匹配不到它们
     * @see #history(String, Integer, String, Integer, String)
     */
    public List<ReleaseHistoryItem> history(String application, Integer limit, String kind, Integer sinceHours,
                                           String image, String operator) {
        return history(application, limit, kind, sinceHours, image, operator, null, null);
    }

    /**
     * 历史摘要，倒序（可按镜像、操作人、环境、触发各筛一层）。
     *
     * @param environment 只看这个集群的记录，可空；精确匹配，校验口径与上报的 {@code environment} 相同
     * @param trigger     只看这种起法的记录，可空；精确匹配（`ci/gitlab#1234` 这种带特殊字符的值也能命中，
     *                    前提是调用方按 URL 规则编码过）
     * @see #history(String, Integer, String, Integer, String, String)
     */
    public List<ReleaseHistoryItem> history(String application, Integer limit, String kind, Integer sinceHours,
                                           String image, String operator, String environment, String trigger) {
        return history(application, limit, kind, sinceHours, image, operator, environment, trigger, null);
    }

    /**
     * 同上，再多一个批次条件：按 {@code batch_no} 精确筛，翻「这批里谁重发过、几点发的」。
     * <p>
     * 与上报口共用同一份判据（{@link #optionalBatchNo}）：空白当没给、≤{@value #MAX_BATCH_NO_LENGTH}、
     * 拒控制字符。没有批次的记录（老数据、回滚、没给 {@code --batch-no} 的发布）任何批次条件都匹配不到。
     *
     * @param batchNo 只看这一批，可空
     * @see #history(String, Integer, String, Integer, String, String, String, String)
     */
    public List<ReleaseHistoryItem> history(String application, Integer limit, String kind, Integer sinceHours,
                                           String image, String operator, String environment, String trigger,
                                           String batchNo) {
        String app = trim(application);
        if (app != null) {
            requireApplication(app);
        }
        return repository.findHistory(app, optionalKind(kind), cutoff(sinceHours), clamp(limit),
                optionalImage(image), optionalOperator(operator), optionalEnvironment(environment),
                optionalTrigger(trigger), optionalBatchNo(batchNo));
    }

    /**
     * 一批现在到哪了：这批里每个服务取最近一条记录，按调用方给的清单算出「谁没发」。
     * <p>
     * 清单（{@code applications}）是关键：库里只知道「谁上报过这一批」，不知道「本该有谁」。
     * 不给清单时只报「这批上报了哪几个」，{@code expected} 与 {@code missing} 都留 {@code null}——
     * 不假装「这批只有这两个」，那样漏发的那个永远不出现。
     *
     * @param batchNo      变更单号，必填；空格子等于没给（400）
     * @param applications 逗号分隔的应有服务，可空；去空白、去重，上限 {@value #MAX_BATCH_APPLICATIONS}
     * @param environment  只看这个集群，可空（同一批号在 staging 与 prod 可能各发一次）
     */
    public ReleaseBatchView batch(String batchNo, String applications, String environment) {
        String no = optionalBatchNo(batchNo);
        if (no == null) {
            throw new ReleaseReportException("400", "batchNo 不能为空：按批查总得说清是哪一批");
        }
        List<String> expected = parseBatchApplications(applications);
        String env = optionalEnvironment(environment);
        // 仓储按 id 倒序给，所以「每个服务第一次出现」就是它最近的那条；同一趟顺带数「发了几次」
        Map<String, ReleaseBatchRow> latest = new LinkedHashMap<>();
        Map<String, Integer> attempts = new HashMap<>();
        for (ReleaseBatchRow row : repository.findBatch(no, env)) {
            latest.putIfAbsent(row.application(), row);
            attempts.merge(row.application(), 1, Integer::sum);
        }
        List<ReleaseBatchItem> items = new ArrayList<>(latest.size());
        List<String> missing = expected == null ? null : new ArrayList<>();
        int reported = 0;
        int failed = 0;
        for (String app : expected == null ? latest.keySet() : expected) {
            ReleaseBatchRow row = latest.get(app);
            if (row == null) {
                missing.add(app);
                items.add(new ReleaseBatchItem(app, ReleaseBatchItem.STATE_MISSING, 0, null, null, null, null));
                continue;
            }
            items.add(new ReleaseBatchItem(app,
                    row.ok() ? ReleaseBatchItem.STATE_OK : ReleaseBatchItem.STATE_FAILED,
                    attempts.getOrDefault(app, 1),
                    row.image(), row.revision(), row.finishedAt(), row.operator()));
            reported++;
            if (!row.ok()) {
                failed++;
            }
        }
        return new ReleaseBatchView(no, expected == null ? null : expected.size(), reported, failed, missing, items);
    }

    /**
     * 清单按 {@code application} 同一套规则校验；不给返回 {@code null}（与「给了空清单」区分开：
     * 给了却一个都没有是 400，静默当成「没给」会让人以为在查整批）。
     */
    private static List<String> parseBatchApplications(String applications) {
        String value = trim(applications);
        if (value == null) {
            return null;
        }
        List<String> apps = new ArrayList<>();
        for (String item : value.split(",")) {
            String app = trim(item);
            if (app == null || apps.contains(app)) {
                continue;
            }
            requireApplicationStatic(app);
            apps.add(app);
        }
        if (apps.isEmpty()) {
            throw new ReleaseReportException("400", "applications 里没有服务名");
        }
        if (apps.size() > MAX_BATCH_APPLICATIONS) {
            throw new ReleaseReportException("400", "applications 最多 " + MAX_BATCH_APPLICATIONS + " 个服务");
        }
        return apps;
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
        return stats(application, days, null);
    }

    /**
     * 同上，再按环境筛一层：同一服务 staging 与 prod 各一套时，「这周成功率」混着算会被一次 staging
     * 红拉下去。四条查询（次数、最后一条、重启、存活）必须同一口径，否则同一行里的数字互相对不上。
     *
     * @param environment 只看这个集群，可空；精确匹配，校验口径与上报的 {@code environment} 相同
     */
    public List<ReleaseStatsItem> stats(String application, Integer days, String environment) {
        String app = trim(application);
        if (app != null) {
            requireApplication(app);
        }
        String env = optionalEnvironment(environment);
        Instant since = Instant.now().minus(Duration.ofDays(clampDays(days)));
        List<ReleaseStatsItem> counts = repository.countByApplication(app, since, env);
        Map<String, ReleaseRecord> latest = new HashMap<>(counts.size() * 2);
        for (ReleaseRecord record : repository.findLatestInWindow(app, since, env)) {
            latest.putIfAbsent(record.application(), record);
        }
        Map<String, Integer> reboots = countReboots(repository.findImageRuns(app, since, env));
        Map<String, RollbackGaps> gaps = countRollbackGaps(repository.findRollbackRuns(app, since, env));
        List<ReleaseStatsItem> rows = new ArrayList<>(counts.size());
        for (ReleaseStatsItem count : counts) {
            ReleaseRecord last = latest.get(count.application());
            RollbackGaps gap = gaps.getOrDefault(count.application(), RollbackGaps.EMPTY);
            rows.add(new ReleaseStatsItem(count.application(), count.releases(), count.failed(),
                    count.rollbacks(), reboots.getOrDefault(count.application(), 0),
                    gap.samples(), gap.avgMinutes(), gap.maxMinutes(),
                    successRate(count.releases(), count.failed()),
                    last == null ? null : last.finishedAt(),
                    last == null || last.ok(),
                    last == null ? null : last.kind()));
        }
        return rows;
    }

    /**
     * 按操作人聚合（只按天给窗口）：保留给内部调用，等价于 {@code sinceHours} 传 {@code null}。
     */
    public List<ReleaseOperatorStatsItem> operatorStats(String application, Integer days) {
        return operatorStats(application, days, null);
    }

    /**
     * 按操作人聚合的发布统计：每个人窗口内发了几次、红了几次、撤了几次。
     * <p>
     * 与 {@link #stats(String, Integer)} 同一个窗口口径（{@code days} 默认 7、上限 30、非正数按默认），
     * 两边的数字才对得上。{@code operator} 为 {@code null} 的那一组是「没记下人」的记录，
     * 服务端不编造名字，交给调用方显示成「(未记录)」。
     *
     * @param application 为空取所有服务
     * @param days        窗口天数，默认 {@value #DEFAULT_STATS_DAYS}、上限 {@value #MAX_STATS_DAYS}
     * @param sinceHours  按小时算窗口，上限 {@value #MAX_STATS_HOURS}；与 {@code days} 二选一，同时给 400
     */
    public List<ReleaseOperatorStatsItem> operatorStats(String application, Integer days, Integer sinceHours) {
        return operatorStats(application, days, sinceHours, null);
    }

    /**
     * 同上，再按环境筛一层：与 {@link #stats(String, Integer, String)} 同一口径，
     * 否则「谁老红」和「这周红了几个」会各说各的。
     *
     * @param environment 只看这个集群，可空
     */
    public List<ReleaseOperatorStatsItem> operatorStats(String application, Integer days, Integer sinceHours,
                                                        String environment) {
        String app = trim(application);
        if (app != null) {
            requireApplication(app);
        }
        String env = optionalEnvironment(environment);
        Instant since = operatorSince(days, sinceHours);
        List<ReleaseOperatorCount> counts = repository.countByOperator(app, since, env);
        List<ReleaseOperatorStatsItem> rows = new ArrayList<>(counts.size());
        for (ReleaseOperatorCount count : counts) {
            rows.add(new ReleaseOperatorStatsItem(count.operator(), count.releases(), count.failed(),
                    count.rollbacks(), successRate(count.releases(), count.failed()), count.lastFinishedAt()));
        }
        return rows;
    }

    /**
     * 「那版活了多久」：每张回滚单与它撤掉的那版发布的时间差，按服务汇总成样本数 / 平均 / 最久。
     * <p>
     * 跨窗口的配对由仓储负责（被撤的那版可能早于窗口），这里只管算。配不上「前一版」的回滚不进样本
     * （仍进 {@code rollbacks} 计数）；负间隔跳过——报告体被补传时 {@code finished_at} 可能早于那次发布，
     * 让一个坏时间把平均值带偏不值得。
     */
    static Map<String, RollbackGaps> countRollbackGaps(List<ReleaseRollbackRun> runs) {
        Map<String, long[]> acc = new HashMap<>();
        for (ReleaseRollbackRun run : runs) {
            if (run.application() == null || run.releasedAt() == null || run.rolledBackAt() == null) {
                continue;
            }
            long minutes = Duration.between(run.releasedAt(), run.rolledBackAt()).toMillis();
            if (minutes < 0) {
                continue;
            }
            long[] slot = acc.computeIfAbsent(run.application(), key -> new long[3]);
            slot[0]++;                 // 样本数
            slot[1] += minutes;        // 总和（毫秒）
            slot[2] = Math.max(slot[2], minutes);   // 最久（毫秒）
        }
        Map<String, RollbackGaps> gaps = new HashMap<>(acc.size() * 2);
        for (Map.Entry<String, long[]> entry : acc.entrySet()) {
            long[] slot = entry.getValue();
            gaps.put(entry.getKey(), new RollbackGaps((int) slot[0], minutes(slot[1] / (double) slot[0]),
                    minutes(slot[2])));
        }
        return gaps;
    }

    /** 毫秒换成分钟、保留一位小数：值班看的是「十分钟还是两周」，多给几位只是噪声。 */
    private static double minutes(double millis) {
        return Math.round(millis / 600.0) / 100.0;
    }

    /**
     * 一个服务的回滚存活统计。{@code EMPTY} 表示「这次窗口内没有可算的样本」，
     * 此时平均值与最大值必须是 {@code null}：写成 0 会被读成「一发布就被撤」，意思正好相反。
     */
    /** 核对率的累加器：一张张回滚单往上加，最后换成不可变的 item。 */
    private static final class TargetTally {
        private int rollbacks;
        private int checked;
        private int known;
        private int unknown;
        private int unfilled;
        private Instant lastUnfilledAt;
        private Integer maxHops;
        private Integer lastHops;
        private Instant lastUnknownAt;
    }

    record RollbackGaps(int samples, Double avgMinutes, Double maxMinutes) {

        static final RollbackGaps EMPTY = new RollbackGaps(0, null, null);
    }

    /**
     * 「同一镜像重复发布」的次数：正序扫一遍，同服务且镜像与上一条相同就记一次。
     * <p>
     * 不做成 SQL：数「相邻重复」要窗口函数或自连接，比这十几行难读，而记录量是「每次发布一行」。
     * 明细里不会有空镜像（查询时就过滤了），但仍按「空不参与比较」写，免得哪天换了查询。
     */
    static Map<String, Integer> countReboots(List<ReleaseImageRun> runs) {
        Map<String, Integer> counts = new HashMap<>();
        String lastApplication = null;
        String lastImage = null;
        for (ReleaseImageRun run : runs) {
            if (run.application() == null || run.imageTag() == null) {
                // 镜像不明的一条把「相邻」打断：不知道中间那条是什么镜像，就不能说前后两次同一个
                lastApplication = null;
                lastImage = null;
                continue;
            }
            if (run.application().equals(lastApplication) && run.imageTag().equals(lastImage)) {
                counts.merge(run.application(), 1, Integer::sum);
            }
            lastApplication = run.application();
            lastImage = run.imageTag();
        }
        return counts;
    }

    /**
     * 回滚目标核对率：窗口内每个服务的回滚单里，有多少滚到了发布台账里查不到的版本。
     * <p>
     * 判定复用 {@link ReleaseReportRepository#hasReleaseWithVersion}——与告警
     * {@code AthenaReleaseRollbackUnknownVersion} 是同一个函数。两个口如果各写一套 SQL，
     * 迟早出现「这里 100% 命中、告警却在响」，查的人先怀疑数据。
     *
     * @param days 窗口天数，默认 {@value #DEFAULT_STATS_DAYS}、上限 {@value #MAX_STATS_DAYS}
     */
    public List<ReleaseRollbackTargetStatsItem> rollbackTargets(String application, Integer days) {
        return rollbackTargets(application, days, null);
    }

    /**
     * 同上，额外按环境筛：两个集群各跑一套时，staging 漏填 `--rolled-back-to` 会把 prod 的核对率
     * 一起拉下去，`maxHops` 也会把另一个集群的跨度混进来（那边的 revision 编号与这边不是一套）。
     * <p>
     * 「填的目标版本发过没有」仍按全量判（{@link ReleaseReportRepository#hasReleaseWithVersion}）：
     * 同一镜像 tag 在哪个集群发过都算发过，这不是按集群分的事实。
     *
     * @param environment 精确匹配；{@code null} 或 trim 后为空即不过滤
     */
    public List<ReleaseRollbackTargetStatsItem> rollbackTargets(String application, Integer days,
                                                                String environment) {
        String app = trim(application);
        if (app != null) {
            requireApplication(app);
        }
        String env = optionalEnvironment(environment);
        Instant since = Instant.now().minus(Duration.ofDays(clampDays(days)));
        // 跨度靠 revision 位次：两个集群各有一套 revision，混着编会算错，按环境看时位次也按环境取
        Map<String, Map<String, Integer>> positions = ReleaseVersionSpans.positions(
                env == null ? repository.findReleaseSequence() : repository.findReleaseSequence(null, env));
        Map<String, TargetTally> tallies = new LinkedHashMap<>();
        Map<String, Boolean> known = new HashMap<>();
        for (ReleaseRollbackTarget run : env == null ? repository.findRollbackTargets(app, since)
                : repository.findRollbackTargets(app, since, env)) {
            TargetTally tally = tallies.computeIfAbsent(run.application(), key -> new TargetTally());
            tally.rollbacks++;
            if (run.rolledBackTo() == null) {
                // 没填目标：无从核对。单独计数——「没填」是操作习惯，「填了查不到」是数据问题，
                // 两者混在 unknown 里会让人去查台账，其实该改的是填单习惯
                tally.unfilled++;
                if (tally.lastUnfilledAt == null || run.rolledBackAt().isAfter(tally.lastUnfilledAt)) {
                    tally.lastUnfilledAt = run.rolledBackAt();
                }
                // 最近那条没填目标：它就是「刚才那次」，跨度算不出，别拿更早那条的值冒充
                tally.lastHops = null;
                continue;
            }
            tally.checked++;
            boolean hit = known.computeIfAbsent(run.application() + '\u0000' + run.rolledBackTo(),
                    key -> repository.hasReleaseWithVersion(run.application(), run.rolledBackTo()));
            if (hit) {
                tally.known++;
            } else {
                tally.unknown++;
                if (tally.lastUnknownAt == null || run.rolledBackAt().isAfter(tally.lastUnknownAt)) {
                    tally.lastUnknownAt = run.rolledBackAt();
                }
            }
            Integer hops = ReleaseVersionSpans.hops(positions.get(run.application()), run.fromRevision(),
                    run.fromImageTag(), run.rolledBackTo());
            // 查询按 id 升序，最后覆盖到的那条就是最近一次
            tally.lastHops = hops;
            if (hops != null && (tally.maxHops == null || hops > tally.maxHops)) {
                tally.maxHops = hops;
            }
        }
        List<ReleaseRollbackTargetStatsItem> rows = new ArrayList<>(tallies.size());
        for (Map.Entry<String, TargetTally> entry : tallies.entrySet()) {
            TargetTally tally = entry.getValue();
            rows.add(new ReleaseRollbackTargetStatsItem(entry.getKey(), tally.rollbacks, tally.checked,
                    tally.known, tally.unknown, tally.unfilled, hitRate(tally.checked, tally.known),
                    tally.maxHops, tally.lastHops, tally.lastUnknownAt, tally.lastUnfilledAt));
        }
        rows.sort(Comparator.comparingInt(ReleaseRollbackTargetStatsItem::unknown).reversed()
                .thenComparing(ReleaseRollbackTargetStatsItem::application));
        return rows;
    }

    /**
     * 发布版本台账：按 {@code (application, imageTag)} 聚合窗口内的发布，最近还在发的排前面。
     * <p>
     * 用 {@link LinkedHashMap} 顺序聚合，不写 {@code GROUP BY ... MAX(finished_at)}：这里是几十行数据，
     * 而且要的「首次 / 末次 / 最近一次的结论与 revision」放在一条 SQL 里只会更长。
     *
     * @param application 为空取所有服务（每行仍带 application）
     * @param days        窗口天数，默认 {@value #DEFAULT_STATS_DAYS}、上限 {@value #MAX_STATS_DAYS}；
     *                    非正数按默认值处理
     */
    public List<ReleaseVersionItem> versions(String application, Integer days) {
        return versions(application, days, null);
    }

    /**
     * 同上，额外按环境筛：同一镜像在 staging 与 prod 各发过一次时，「发过 2 次、1 次失败」是两个集群
     * 加起来的账，而「上次成功 / 还能再退几个」会被另一个集群的记录带偏。
     *
     * @param environment 精确匹配；{@code null} 或 trim 后为空即不过滤。超长（120）与含控制字符是
     *                    {@code 400}，在查库之前拦下
     */
    public List<ReleaseVersionItem> versions(String application, Integer days, String environment) {
        String app = trim(application);
        if (app != null) {
            requireApplication(app);
        }
        String env = optionalEnvironment(environment);
        Instant since = Instant.now().minus(Duration.ofDays(clampDays(days)));
        // 位次按镜像编：同一镜像重发不该让后面的版本挪位（与回滚跨度的 revision 编号是两回事）；
        // 按环境看台账时位次也按环境编，否则别的集群发过的镜像会白占一格
        Map<String, Map<String, Integer>> imagePositions = ReleaseVersionSpans.imagePositions(
                env == null ? repository.findReleaseSequence() : repository.findReleaseSequence(null, env));
        Map<String, ReleaseVersionItem> merged = new LinkedHashMap<>();
        for (ReleaseVersionRun run : env == null ? repository.findVersionRuns(app, since)
                : repository.findVersionRuns(app, since, env)) {
            if (run.application() == null || run.imageTag() == null) {
                continue;
            }
            Map<String, Integer> byImage = imagePositions.get(run.application());
            Integer earlier = byImage == null ? null : byImage.get(run.imageTag());
            String key = run.application() + '\u0000' + run.imageTag();
            ReleaseVersionItem before = merged.get(key);
            if (before == null) {
                merged.put(key, new ReleaseVersionItem(run.application(), run.imageTag(), 1, run.ok() ? 0 : 1,
                        run.finishedAt(), run.finishedAt(), run.ok(), run.revision(), earlier));
                continue;
            }
            merged.put(key, new ReleaseVersionItem(before.application(), before.imageTag(),
                    before.releases() + 1, before.failed() + (run.ok() ? 0 : 1),
                    earliest(before.firstFinishedAt(), run.finishedAt()), run.finishedAt(), run.ok(),
                    run.revision(), earlier));
        }
        List<ReleaseVersionItem> rows = new ArrayList<>(merged.values());
        rows.sort((left, right) -> right.lastFinishedAt().compareTo(left.lastFinishedAt()));
        return rows;
    }

    private static Instant earliest(Instant left, Instant right) {
        if (left == null) {
            return right;
        }
        if (right == null) {
            return left;
        }
        return left.isBefore(right) ? left : right;
    }

    /**
     * 容量视图：每个服务多少行、超期多少行、真删会少多少。
     * <p>
     * 只读、不写库——「不自动清理」的决定不变，这里只提供拍板要看的那几个数。
     *
     * @param application   为空取所有服务
     * @param olderThanDays 超期天数，默认 {@value #DEFAULT_RETENTION_DAYS}、下限 {@value #MIN_RETENTION_DAYS}、
     *                      上限 {@value #MAX_RETENTION_DAYS}
     */
    public ReleaseRetentionSummary retention(String application, Integer olderThanDays) {
        String app = trim(application);
        if (app != null) {
            requireApplication(app);
        }
        int days = retentionDays(olderThanDays);
        Instant cutoff = Instant.now().minus(Duration.ofDays(days));
        List<ReleaseRetentionItem> items = plan(repository.summarize(app, cutoff), cutoff);
        List<ReleaseRetentionTier> tiers = retentionTiers(app);
        int total = 0;
        int older = 0;
        int wouldDelete = 0;
        int pinned = 0;
        Instant oldest = null;
        Instant newest = null;
        for (ReleaseRetentionItem item : items) {
            total += item.total();
            older += item.older();
            wouldDelete += item.wouldDelete();
            pinned += item.pinned() ? 1 : 0;
            if (item.oldestFinishedAt() != null && (oldest == null || item.oldestFinishedAt().isBefore(oldest))) {
                oldest = item.oldestFinishedAt();
            }
            if (item.newestFinishedAt() != null && (newest == null || item.newestFinishedAt().isAfter(newest))) {
                newest = item.newestFinishedAt();
            }
        }
        return new ReleaseRetentionSummary(days, cutoff, total, older, wouldDelete, pinned, tiers,
                oldest, newest, items);
    }

    /**
     * 清理超期记录：默认只预演，{@code confirm=true} 才真删。
     * <p>
     * 预演与真删共用同一份读数，所以预演给出的 {@code wouldDelete} 就是真删会消失的行数；
     * 真正的删除量仍以 JDBC 影响行数为准——预演到真删之间可能又推进来一条。
     *
     * @param application   为空清所有服务
     * @param olderThanDays 超期天数，口径同 {@link #retention(String, Integer)}
     * @param confirm       false 只预演；true 真删
     */
    public ReleaseRetentionCleanup cleanup(String application, Integer olderThanDays, boolean confirm) {
        String app = trim(application);
        if (app != null) {
            requireApplication(app);
        }
        int days = retentionDays(olderThanDays);
        Instant cutoff = Instant.now().minus(Duration.ofDays(days));
        List<ReleaseRetentionItem> items = plan(repository.summarize(app, cutoff), cutoff);
        int wouldDelete = items.stream().mapToInt(ReleaseRetentionItem::wouldDelete).sum();
        // 删之前问一次「会删哪段」：cutoff 只是闸门，被删的行可能全落在它之前的某几天里。
        // 预演时问的是同一件事——「点了 confirm 会消失的是这段」。
        ReleaseRetentionRemoved removed = repository.removedRange(app, cutoff);
        if (removed == null) {
            removed = ReleaseRetentionRemoved.none();
        }
        if (!confirm) {
            return new ReleaseRetentionCleanup(true, days, cutoff, wouldDelete, 0, removed, items);
        }
        int deleted = repository.deleteOlderThan(app, cutoff);
        log.warn("清理发布记录：olderThanDays={}、application={}、wouldDelete={}、deleted={}、cutoff={}、removed={}~{}",
                days, app == null ? "*" : app, wouldDelete, deleted, cutoff, removed.oldest(), removed.newest());
        return new ReleaseRetentionCleanup(false, days, cutoff, wouldDelete, deleted, removed, items);
    }

    /**
     * 把仓储读数补齐成「清理计划」：最新一条也超期的服务标 {@code pinned}，且那一行不计入待删。
     * <p>
     * 留最新一条不是洁癖：{@code /release/last} 和重启后回填三个 Gauge 都只认它，
     * 删空会让接口变 404、指标凭空消失。
     */
    /**
     * 四档参考读数：同一时刻减出四个 cutoff，一次查回来再按档汇总。
     *
     * @param app 服务名，null 表示全部
     * @return 固定四档，顺序与 {@link #RETENTION_TIER_DAYS} 一致
     */
    private List<ReleaseRetentionTier> retentionTiers(String app) {
        Instant now = Instant.now();
        List<Instant> cutoffs = new ArrayList<>(RETENTION_TIER_DAYS.length);
        for (int days : RETENTION_TIER_DAYS) {
            cutoffs.add(now.minus(Duration.ofDays(days)));
        }
        List<ReleaseRetentionTierRow> rows = repository.summarizeTiers(app, cutoffs);
        List<ReleaseRetentionTier> tiers = new ArrayList<>(RETENTION_TIER_DAYS.length);
        for (int i = 0; i < RETENTION_TIER_DAYS.length; i++) {
            Instant tierCutoff = cutoffs.get(i);
            int older = 0;
            int pinned = 0;
            for (ReleaseRetentionTierRow row : rows) {
                older += row.olderAt(i);
                if (row.newestFinishedAt() != null && row.newestFinishedAt().isBefore(tierCutoff)) {
                    pinned++;
                }
            }
            tiers.add(new ReleaseRetentionTier(RETENTION_TIER_DAYS[i], tierCutoff, older,
                    Math.max(0, older - pinned), pinned));
        }
        return tiers;
    }

    private static List<ReleaseRetentionItem> plan(List<ReleaseRetentionItem> rows, Instant cutoff) {
        List<ReleaseRetentionItem> items = new ArrayList<>(rows.size());
        for (ReleaseRetentionItem row : rows) {
            boolean pinned = row.newestFinishedAt() != null && row.newestFinishedAt().isBefore(cutoff);
            int wouldDelete = pinned ? Math.max(0, row.total() - 1) : row.older();
            items.add(new ReleaseRetentionItem(row.application(), row.total(), row.older(), wouldDelete,
                    row.oldestFinishedAt(), row.newestFinishedAt(), pinned));
        }
        return items;
    }

    /** 留存天数：不传取默认；小于下限直接 400（这是删除的手，不能默默按默认值走）；超上限夹断。 */
    static int retentionDays(Integer olderThanDays) {
        if (olderThanDays == null) {
            return DEFAULT_RETENTION_DAYS;
        }
        if (olderThanDays <= 0 || olderThanDays < MIN_RETENTION_DAYS) {
            throw new ReleaseReportException("400", "olderThanDays 不能小于 " + MIN_RETENTION_DAYS
                    + " 天（这个参数直接决定删多少）：" + olderThanDays);
        }
        return Math.min(olderThanDays, MAX_RETENTION_DAYS);
    }

    /**
     * 按人统计的窗口起点：{@code sinceHours} 与 {@code days} 二选一。
     * <p>
     * 两个都给就 400——它们说的是同一件事的两种单位，同时出现只会是复制粘贴残留，
     * 静默取其一会让人以为自己设的窗口生效了（见 design/release-operator-stats-hours.md）。
     * {@code sinceHours} 非正数当作没给，回落到 {@code days}；超过上限夹住而不是报错，
     * 与 {@code clampDays} 手感一致。
     */
    static Instant operatorSince(Integer days, Integer sinceHours) {
        Integer hours = sinceHours == null || sinceHours <= 0 ? null : sinceHours;
        if (hours != null && days != null) {
            throw new ReleaseReportException("400", "days 与 sinceHours 二选一：同时给不知道该按哪个窗口算");
        }
        if (hours != null) {
            return Instant.now().minus(Duration.ofHours(Math.min(hours, MAX_STATS_HOURS)));
        }
        return Instant.now().minus(Duration.ofDays(clampDays(days)));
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

    /** 核对命中率；没有核对过就是 {@code null}（0 会被读成「一次都没命中」，意思相反）。 */
    static Double hitRate(int checked, int known) {
        if (checked <= 0) {
            return null;
        }
        return Math.round(known * 100.0d / checked) / 100.0d;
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

    private static void requireApplicationStatic(String application) {
        if (application.length() > MAX_APPLICATION_LENGTH) {
            throw new ReleaseReportException("400", "application 超过 " + MAX_APPLICATION_LENGTH + " 字符");
        }
        if (!APPLICATION_PATTERN.matcher(application).matches()) {
            throw new ReleaseReportException("400", "application 只允许字母、数字、点、下划线、中划线：" + application);
        }
    }

    private String requireApplication(String application) {
        String app = trim(application);
        if (app == null) {
            throw new ReleaseReportException("400", "缺 application（服务名，同时是 metric 标签）");
        }
        requireApplicationStatic(app);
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

    private static String optionalImage(String image) {
        String value = trim(image);
        if (value == null) {
            return null;
        }
        if (value.length() > MAX_IMAGE_LENGTH) {
            throw new ReleaseReportException("400", "image 超过 " + MAX_IMAGE_LENGTH + " 字符");
        }
        if (CONTROL_CHAR_PATTERN.matcher(value).find()) {
            throw new ReleaseReportException("400", "image 不允许控制字符（换行、制表符等）");
        }
        return value;
    }

    /**
     * 请求号：写入与查询共用同一档（同一个方法，避免「写得进去、查不出来」）。
     * 空白当没传——写入侧存 {@code NULL}，查询侧好让「两个坐标都没给」那条 400 生效。
     */
    private static String optionalRequestNo(String requestNo) {
        String value = trim(requestNo);
        if (value == null) {
            return null;
        }
        if (value.length() > MAX_REQUEST_NO_LENGTH) {
            throw new ReleaseReportException("400", "requestNo 超过 " + MAX_REQUEST_NO_LENGTH + " 字符");
        }
        if (CONTROL_CHAR_PATTERN.matcher(value).find()) {
            throw new ReleaseReportException("400", "requestNo 不允许控制字符（换行、制表符等）");
        }
        return value;
    }

    /** 订单号：只做长度与控制字符校验（没有查询入口，但 {@code order_id} 是 VARCHAR(64)）。 */
    private static String optionalOrderId(String orderId) {
        String value = trim(orderId);
        if (value == null) {
            return null;
        }
        if (value.length() > MAX_ORDER_ID_LENGTH) {
            throw new ReleaseReportException("400", "orderId 超过 " + MAX_ORDER_ID_LENGTH + " 字符");
        }
        if (CONTROL_CHAR_PATTERN.matcher(value).find()) {
            throw new ReleaseReportException("400", "orderId 不允许控制字符（换行、制表符等）");
        }
        return value;
    }

    /**
     * 操作人：可空、与 ticketPath/revision 同一套校验——超标会让 MySQL 报 Data too long，
     * 那在调用方看来只是「上传失败」，错因得留在入口。
     */
    /**
     * 变更单号：只做长度与控制字符校验，字符集不限制（{@code CHG-20261222-01}、{@code REL 1222/3} 都要能进）。
     * 空白按「没给」处理：调用方把空变量拼进 URL 是常事，不该因此 400。
     */
    private static String optionalBatchNo(String batchNo) {
        String value = trim(batchNo);
        if (value == null) {
            return null;
        }
        if (value.length() > MAX_BATCH_NO_LENGTH) {
            throw new ReleaseReportException("400", "batchNo 超过 " + MAX_BATCH_NO_LENGTH + " 字符");
        }
        if (CONTROL_CHAR_PATTERN.matcher(value).find()) {
            throw new ReleaseReportException("400", "batchNo 不允许控制字符（换行、制表符等）");
        }
        return value;
    }

    private static String optionalOperator(String operator) {
        String value = trim(operator);
        if (value == null) {
            return null;
        }
        if (value.length() > MAX_OPERATOR_LENGTH) {
            throw new ReleaseReportException("400", "operator 超过 " + MAX_OPERATOR_LENGTH + " 字符");
        }
        if (CONTROL_CHAR_PATTERN.matcher(value).find()) {
            throw new ReleaseReportException("400", "operator 不允许控制字符（换行、制表符等）");
        }
        return value;
    }

    private static String optionalEnvironment(String environment) {
        String value = trim(environment);
        if (value == null) {
            return null;
        }
        if (value.length() > MAX_ENVIRONMENT_LENGTH) {
            throw new ReleaseReportException("400", "environment 超过 " + MAX_ENVIRONMENT_LENGTH + " 字符");
        }
        if (CONTROL_CHAR_PATTERN.matcher(value).find()) {
            throw new ReleaseReportException("400", "environment 不允许控制字符（换行、制表符等）");
        }
        return value;
    }

    private static String optionalTrigger(String trigger) {
        String value = trim(trigger);
        if (value == null) {
            return null;
        }
        if (value.length() > MAX_TRIGGER_LENGTH) {
            throw new ReleaseReportException("400", "trigger 超过 " + MAX_TRIGGER_LENGTH + " 字符");
        }
        if (CONTROL_CHAR_PATTERN.matcher(value).find()) {
            throw new ReleaseReportException("400", "trigger 不允许控制字符（换行、制表符等）");
        }
        return value;
    }

    private static String optionalRevisionField(String revision) {
        String value = trim(revision);
        if (value == null) {
            return null;
        }
        if (value.length() > MAX_REVISION_LENGTH) {
            throw new ReleaseReportException("400", "revision 超过 " + MAX_REVISION_LENGTH + " 字符");
        }
        if (CONTROL_CHAR_PATTERN.matcher(value).find()) {
            throw new ReleaseReportException("400", "revision 不允许控制字符（换行、制表符等）");
        }
        return value;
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
