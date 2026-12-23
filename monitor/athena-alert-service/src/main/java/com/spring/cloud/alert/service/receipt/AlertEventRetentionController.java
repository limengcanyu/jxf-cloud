package com.spring.cloud.alert.service.receipt;

import com.spring.cloud.common.dto.Result;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 告警事件留存的两个接口：预演（会删多少）与立即清理。
 *
 * <p>不学 {@code release_record} 那样要 {@code confirm=true}：那边是无人值守也会删的账，
 * 这里删的是「已恢复且半年前」，定时器本来就会删——保护该由窗口承担，而不是多按一次确认。</p>
 */
@RestController
public class AlertEventRetentionController {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final AlertEventRetentionService service;

    private final AlertEventRetentionScheduler scheduler;

    public AlertEventRetentionController(AlertEventRetentionService service, AlertEventRetentionScheduler scheduler) {
        this.service = service;
        this.scheduler = scheduler;
    }

    @GetMapping(path = "/alert/events/retention")
    public Result retention() {
        AlertEventRetentionService.Snapshot snapshot = service.preview(Instant.now());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("enabled", scheduler.enabled());
        data.put("days", snapshot.days());
        data.put("cutoff", format(snapshot.cutoff()));
        data.put("deletable", snapshot.deletable());
        data.put("orphanAcks", snapshot.orphanAcks());
        data.put("firing", snapshot.firing());
        data.put("lastPurged", scheduler.lastPurged());
        data.put("nextRunAt", format(scheduler.nextRunEpochMilli()));
        data.put("inFlight", scheduler.inFlight());
        return success(data);
    }

    @PostMapping(path = "/alert/events/purge")
    public Result purge() {
        AlertEventRetentionScheduler.RunResult result = scheduler.runOnce();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("skipped", result.skipped());
        data.put("success", result.success());
        if (result.result() != null) {
            data.put("deletedEvents", result.result().deletedEvents());
            data.put("deletedAcks", result.result().deletedAcks());
            data.put("batches", result.result().batches());
            data.put("cutoff", format(result.result().cutoff()));
        }
        data.put("durationMillis", result.durationMillis());
        return success(data);
    }

    /**
     * 时间一律按东八区格式化，和回执列表的口径一致；没有值就给 null，别给空串。
     */
    private static Object format(Instant instant) {
        return instant == null ? null : LocalDateTime.ofInstant(instant, ZONE).toString();
    }

    private static Object format(long epochMilli) {
        return epochMilli <= 0 ? null : format(Instant.ofEpochMilli(epochMilli));
    }

    private static Result success(Object data) {
        return Result.builder().code(Result.SUCCESS_CODE).message("ok").data(data).build();
    }
}
