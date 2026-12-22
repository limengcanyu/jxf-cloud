package com.spring.cloud.alert.service.release;

import com.spring.cloud.common.dto.Result;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 发布记录十三个接口：发布流程推报告、回滚收尾推记录、值班/面板查最近一次、历史、单条详情、统计、
 * 版本台账、留存视图与清理、按批看「发全了没有」，以及结构体检（按镜像查记录那条索引在不在）。
 * 错误统一走 {@code Result} 的 code（400 参数、404 没有记录），HTTP 状态保持 200。
 */
@RestController
public class ReleaseReportController {

    private final ReleaseReportService service;

    private final ReleaseSchemaCheck schemaCheck;

    public ReleaseReportController(ReleaseReportService service, ReleaseSchemaCheck schemaCheck) {
        this.service = service;
        this.schemaCheck = schemaCheck;
    }

    @PostMapping(path = "/release/report")
    public Result report(@RequestParam(value = "application", required = false) String application,
                         @RequestParam(value = "ticketPath", required = false) String ticketPath,
                         @RequestParam(value = "image", required = false) String image,
                         @RequestParam(value = "revision", required = false) String revision,
                         @RequestParam(value = "operator", required = false) String operator,
                         @RequestParam(value = "environment", required = false) String environment,
                         @RequestParam(value = "trigger", required = false) String trigger,
                         @RequestParam(value = "batchNo", required = false) String batchNo,
                         @RequestBody(required = false) String body) {
        try {
            return success(service.record(application, ticketPath, image, revision, operator, environment, trigger,
                    batchNo, body));
        } catch (ReleaseReportException e) {
            return failure(e);
        }
    }

    @PostMapping(path = "/release/rollback")
    public Result rollback(@RequestParam(value = "application", required = false) String application,
                           @RequestParam(value = "ticketPath", required = false) String ticketPath,
                           @RequestParam(value = "rolledBackTo", required = false) String rolledBackTo,
                           @RequestParam(value = "image", required = false) String image,
                           @RequestParam(value = "revision", required = false) String revision,
                           @RequestParam(value = "operator", required = false) String operator,
                           @RequestParam(value = "environment", required = false) String environment,
                           @RequestParam(value = "trigger", required = false) String trigger) {
        try {
            return success(service.recordRollback(application, ticketPath, rolledBackTo, image, revision, operator,
                    environment, trigger));
        } catch (ReleaseReportException e) {
            return failure(e);
        }
    }

    @GetMapping(path = "/release/history")
    public Result history(@RequestParam(value = "application", required = false) String application,
                          @RequestParam(value = "limit", required = false) Integer limit,
                          @RequestParam(value = "kind", required = false) String kind,
                          @RequestParam(value = "sinceHours", required = false) Integer sinceHours,
                          @RequestParam(value = "image", required = false) String image,
                          @RequestParam(value = "operator", required = false) String operator,
                          @RequestParam(value = "environment", required = false) String environment,
                          @RequestParam(value = "trigger", required = false) String trigger,
                          @RequestParam(value = "batchNo", required = false) String batchNo) {
        try {
            return success(service.history(application, limit, kind, sinceHours, image, operator, environment,
                    trigger, batchNo));
        } catch (ReleaseReportException e) {
            return failure(e);
        }
    }

    @GetMapping(path = "/release/stats")
    public Result stats(@RequestParam(value = "application", required = false) String application,
                        @RequestParam(value = "days", required = false) Integer days,
                        @RequestParam(value = "environment", required = false) String environment) {
        try {
            return success(service.stats(application, days, environment));
        } catch (ReleaseReportException e) {
            return failure(e);
        }
    }

    /** 按人看发布统计：谁发得多、谁老红（null 一档是「没记下人」的记录）。 */
    @GetMapping(path = "/release/operator-stats")
    public Result operatorStats(@RequestParam(value = "application", required = false) String application,
                                @RequestParam(value = "days", required = false) Integer days,
                                @RequestParam(value = "sinceHours", required = false) Integer sinceHours,
                                @RequestParam(value = "environment", required = false) String environment) {
        try {
            return success(service.operatorStats(application, days, sinceHours, environment));
        } catch (ReleaseReportException e) {
            return failure(e);
        }
    }

    /** 回滚目标核对率：这个服务撤过几次、几次滚到了台账里查不到的版本（与告警同一个判定）。 */
    /**
     * 回滚目标核对率 / 跨度：带 {@code environment} 时只算这个集群的回滚记录，跨度位次也按这个集群编
     * （两个集群的 revision 不是一套，混着算出来的跨度是错的）。
     */
    @GetMapping(path = "/release/rollback-targets")
    public Result rollbackTargets(@RequestParam(value = "application", required = false) String application,
                                  @RequestParam(value = "days", required = false) Integer days,
                                  @RequestParam(value = "environment", required = false) String environment) {
        try {
            return success(service.rollbackTargets(application, days, environment));
        } catch (ReleaseReportException e) {
            return failure(e);
        }
    }

    /**
     * 版本台账：每个 tag 发过几次、过没过、活了多久（按镜像聚合的 history）。
     * <p>
     * 带 {@code environment} 时只算这个集群的行，「还能再退几个」的位次也按这个集群编——两个集群
     * 混着算时，staging 发过的镜像会白占一格，候选版本看起来比实际更多。
     */
    @GetMapping(path = "/release/versions")
    public Result versions(@RequestParam(value = "application", required = false) String application,
                           @RequestParam(value = "days", required = false) Integer days,
                           @RequestParam(value = "environment", required = false) String environment) {
        try {
            return success(service.versions(application, days, environment));
        } catch (ReleaseReportException e) {
            return failure(e);
        }
    }

    /**
     * 取单条：history 看到哪行红了拿 id 来，或者手上只有冒烟输出的 requestNo——
     * 两个坐标二选一，同时给是调用方写错（400），不是我们替它猜。
     */
    @GetMapping(path = "/release/record")
    public Result record(@RequestParam(value = "id", required = false) Long id,
                         @RequestParam(value = "requestNo", required = false) String requestNo) {
        try {
            return success(service.detail(id, requestNo));
        } catch (ReleaseReportException e) {
            return failure(e);
        }
    }

    /** 只读容量视图：不看这里的数字就动手删，等于闭眼开刀。 */
    @GetMapping(path = "/release/retention")
    public Result retention(@RequestParam(value = "application", required = false) String application,
                            @RequestParam(value = "olderThanDays", required = false) Integer olderThanDays) {
        try {
            return success(service.retention(application, olderThanDays));
        } catch (ReleaseReportException e) {
            return failure(e);
        }
    }

    /** 清理超期记录：不传 confirm 只预演，传 confirm=true 才真删。 */
    @PostMapping(path = "/release/retention/cleanup")
    public Result cleanup(@RequestParam(value = "application", required = false) String application,
                          @RequestParam(value = "olderThanDays", required = false) Integer olderThanDays,
                          @RequestParam(value = "confirm", required = false, defaultValue = "false") boolean confirm) {
        try {
            return success(service.cleanup(application, olderThanDays, confirm));
        } catch (ReleaseReportException e) {
            return failure(e);
        }
    }

    /**
     * 结构体检：{@code idx_release_image} 在不在、列顺序对不对。
     * <p>
     * 每次调用**现查**，不返回启动快照：刚照着 WARN 跑完 {@code ALTER} 的人应当立刻看到 {@code OK}，
     * 不用等重启。索引结构是库级事实，与 kubectl context 无关，所以不收 {@code environment}
     * （理由写在 {@code ReleaseReportControllerEnvironmentTest} 的名单里）。
     */
    @GetMapping(path = "/release/schema")
    public Result schema() {
        ReleaseSchemaCheck.Result result = schemaCheck.check();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("state", result.state().name());
        data.put("index", ReleaseSchemaCheck.INDEX_NAME);
        data.put("columns", result.columns());
        if (result.state() == ReleaseSchemaCheck.State.MISSING) {
            data.put("alter", schemaCheck.alterStatement());
        } else if (result.state() == ReleaseSchemaCheck.State.UNKNOWN) {
            // 连表都没建就叫人去 ALTER 是误导，只给「为什么没查成」
            data.put("note", result.note());
        }
        return success(data);
    }

    /** 最近一条（含报告原文）；{@code environment} 只看这个集群，脚本回执没带主键时拼上它。 */
    /**
     * 一批现在到哪了：给了 {@code applications} 才算得出「谁没发」。
     */
    @GetMapping(path = "/release/batch")
    public Result batch(@RequestParam(value = "batchNo", required = false) String batchNo,
                        @RequestParam(value = "applications", required = false) String applications,
                        @RequestParam(value = "environment", required = false) String environment) {
        try {
            return success(service.batch(batchNo, applications, environment));
        } catch (ReleaseReportException e) {
            return failure(e);
        }
    }

    @GetMapping(path = "/release/last")
    public Result last(@RequestParam(value = "application", required = false) String application,
                       @RequestParam(value = "environment", required = false) String environment) {
        try {
            return success(service.latest(application, environment));
        } catch (ReleaseReportException e) {
            return failure(e);
        }
    }

    private static Result success(Object data) {
        return Result.builder().code(Result.SUCCESS_CODE).message("ok").data(data).build();
    }

    private static Result failure(ReleaseReportException e) {
        return Result.builder().code(e.code()).message(e.getMessage()).build();
    }
}
