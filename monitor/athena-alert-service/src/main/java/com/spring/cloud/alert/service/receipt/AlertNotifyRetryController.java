package com.spring.cloud.alert.service.receipt;

import com.spring.cloud.common.dto.Result;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 重投队列的四个读口：待发/死信列表、汇总、单条死信重投、手动跑一轮。
 *
 * <p>错误同样走 {@code Result} 的 code（400 参数、404 没有这条、409 这条还不是死信），HTTP 保持 200。</p>
 */
@RestController
public class AlertNotifyRetryController {

    private final AlertNotifyRetryService service;

    private final AlertNotifyRetryScheduler scheduler;

    private final AlertNotifyRetryArchiveScheduler archiveScheduler;

    public AlertNotifyRetryController(AlertNotifyRetryService service, AlertNotifyRetryScheduler scheduler,
                                      AlertNotifyRetryArchiveScheduler archiveScheduler) {
        this.service = service;
        this.scheduler = scheduler;
        this.archiveScheduler = archiveScheduler;
    }

    @GetMapping(path = "/alert/notify/retries")
    public Result retries(@RequestParam(value = "status", required = false) String status,
                          @RequestParam(value = "limit", required = false) Integer limit) {
        try {
            return success(service.list(status, limit));
        } catch (AlertReceiptException e) {
            return failure(e);
        }
    }

    /**
     * 值班最常看的一屏：还有几条没发出去、死信几条、下一轮什么时候跑。
     */
    @GetMapping(path = "/alert/notify/retries/summary")
    public Result summary() {
        try {
            Map<String, Object> data = new LinkedHashMap<>();
            Map<String, Integer> counts = service.counts();
            data.put("pending", counts.getOrDefault(AlertNotifyRetryRecord.PENDING, 0));
            data.put("dead", counts.getOrDefault(AlertNotifyRetryRecord.DEAD, 0));
            data.put("enabled", service.enabled());
            data.put("maxAttempts", service.maxAttempts());
            data.put("intervalSeconds", service.interval().toSeconds());
            long next = scheduler.nextRunEpochMilli();
            data.put("nextRunAt", next == 0 ? null : Instant.ofEpochMilli(next).toString());
            data.put("lastSent", service.lastSent());
            data.put("lastFailed", service.lastFailed());
            data.put("lastDead", service.lastDead());
            data.put("inFlight", service.inFlight());
            // 死信不会永远留着：超过保留窗口的会被清掉，这里把窗口与上一轮/下一轮如实交出去。
            data.put("retentionDays", archiveScheduler.retention().toDays());
            data.put("lastPurged", archiveScheduler.lastPurged());
            long nextPurge = archiveScheduler.nextRunEpochMilli();
            data.put("nextPurgeAt", nextPurge == 0 ? null : Instant.ofEpochMilli(nextPurge).toString());
            return success(data);
        } catch (AlertReceiptException e) {
            return failure(e);
        }
    }

    @PostMapping(path = "/alert/notify/retries/{id}/replay")
    public Result replay(@PathVariable("id") long id) {
        try {
            return success(service.replay(id));
        } catch (AlertReceiptException e) {
            return failure(e);
        }
    }

    @PostMapping(path = "/alert/notify/retries/run")
    public Result run() {
        return success(scheduler.runOnce());
    }

    /**
     * 手动清一轮死信。跟 {@code /run} 一样只是「现在就做一次」，不做额外确认：
     * 删掉的都是过期死信，窗口由 {@code retention} 守，不由这个端点守。
     */
    @PostMapping(path = "/alert/notify/retries/purge")
    public Result purge() {
        return success(archiveScheduler.runOnce());
    }

    private static Result success(Object data) {
        return Result.builder().code(Result.SUCCESS_CODE).message("ok").data(data).build();
    }

    private static Result failure(AlertReceiptException e) {
        return Result.builder().code(e.code()).message(e.getMessage()).build();
    }
}
