package com.spring.cloud.alert.service.release;

import com.spring.cloud.common.dto.Result;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 发布记录五个接口：发布流程推报告、回滚收尾推记录、值班/面板查最近一次、历史与统计。
 * 错误统一走 {@code Result} 的 code（400 参数、404 没有记录），HTTP 状态保持 200。
 */
@RestController
public class ReleaseReportController {

    private final ReleaseReportService service;

    public ReleaseReportController(ReleaseReportService service) {
        this.service = service;
    }

    @PostMapping(path = "/release/report")
    public Result report(@RequestParam(value = "application", required = false) String application,
                         @RequestParam(value = "ticketPath", required = false) String ticketPath,
                         @RequestBody(required = false) String body) {
        try {
            return success(service.record(application, ticketPath, body));
        } catch (ReleaseReportException e) {
            return failure(e);
        }
    }

    @PostMapping(path = "/release/rollback")
    public Result rollback(@RequestParam(value = "application", required = false) String application,
                           @RequestParam(value = "ticketPath", required = false) String ticketPath,
                           @RequestParam(value = "rolledBackTo", required = false) String rolledBackTo) {
        try {
            return success(service.recordRollback(application, ticketPath, rolledBackTo));
        } catch (ReleaseReportException e) {
            return failure(e);
        }
    }

    @GetMapping(path = "/release/history")
    public Result history(@RequestParam(value = "application", required = false) String application,
                          @RequestParam(value = "limit", required = false) Integer limit,
                          @RequestParam(value = "kind", required = false) String kind,
                          @RequestParam(value = "sinceHours", required = false) Integer sinceHours) {
        try {
            return success(service.history(application, limit, kind, sinceHours));
        } catch (ReleaseReportException e) {
            return failure(e);
        }
    }

    @GetMapping(path = "/release/stats")
    public Result stats(@RequestParam(value = "application", required = false) String application,
                        @RequestParam(value = "days", required = false) Integer days) {
        try {
            return success(service.stats(application, days));
        } catch (ReleaseReportException e) {
            return failure(e);
        }
    }

    @GetMapping(path = "/release/last")
    public Result last(@RequestParam(value = "application", required = false) String application) {
        try {
            return success(service.latest(application));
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
