package com.spring.cloud.alert.service.receipt;

import com.spring.cloud.common.dto.Result;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 值班用的三个接口：确认、未确认列表、最近事件（交接）。
 * 错误统一走 {@code Result} 的 code（400 参数、404 没有可确认的告警），HTTP 状态保持 200，
 * 和仓库里其它服务的约定一致。
 */
@RestController
public class AlertReceiptController {

    private final AlertReceiptService service;

    public AlertReceiptController(AlertReceiptService service) {
        this.service = service;
    }

    @PostMapping(path = "/alert/ack")
    public Result ack(@RequestBody(required = false) AckRequest request) {
        try {
            return success(service.ack(request));
        } catch (AlertReceiptException e) {
            return failure(e);
        }
    }

    @GetMapping(path = "/alert/pending")
    public Result pending(@RequestParam(value = "limit", required = false) Integer limit) {
        return success(service.pending(limit));
    }

    @GetMapping(path = "/alert/events")
    public Result events(@RequestParam(value = "since", required = false) String since,
                         @RequestParam(value = "limit", required = false) Integer limit) {
        try {
            return success(service.events(since, limit));
        } catch (AlertReceiptException e) {
            return failure(e);
        }
    }

    private static Result success(Object data) {
        return Result.builder().code(Result.SUCCESS_CODE).message("ok").data(data).build();
    }

    private static Result failure(AlertReceiptException e) {
        return Result.builder().code(e.code()).message(e.getMessage()).build();
    }
}
