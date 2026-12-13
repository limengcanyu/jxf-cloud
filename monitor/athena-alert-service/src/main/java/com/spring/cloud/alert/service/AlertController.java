package com.spring.cloud.alert.service;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.spring.cloud.alert.service.entity.grafana.Alert;
import com.spring.cloud.alert.service.entity.grafana.Root;
import com.spring.cloud.alert.service.receipt.AlertReceiptService;
import com.spring.cloud.alert.service.receipt.AlertmanagerPayload;
import lombok.extern.slf4j.Slf4j;
import org.apache.skywalking.oap.server.core.alarm.AlarmMessage;
import org.springframework.util.CollectionUtils;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@Slf4j
@RestController
public class AlertController {

    private final AlertReceiptService alertReceiptService;

    public AlertController(AlertReceiptService alertReceiptService) {
        this.alertReceiptService = alertReceiptService;
    }

    /**
     * http://localhost:8085/alertByGrafana
     *
     * @return
     */
    @RequestMapping("/alertByGrafana")
    public String alertByGrafana(@RequestBody Root root) {
        log.debug("call alertByGrafana param:{}", JSON.toJSONString(root));
        log.debug("root.getMessage: {}", root.getMessage());

        List<Alert> alerts = root.getAlerts();
        if (!CollectionUtils.isEmpty(alerts)) {
            alerts.forEach(alert -> log.debug("alert value: {}", alert.getValueString()));
        }

        return "alert ok";
    }


    /**
     * http://localhost:8085/alertBySkyWalking
     *
     * @return
     */
    @RequestMapping("/alertBySkyWalking")
    public String alertBySkyWalking(@RequestBody List<AlarmMessage> alarmMessageList) {
        log.debug("call alertBySkyWalking alarmMessageList:{}", JSONObject.toJSONString(alarmMessageList));
        return "alert ok";
    }

    /**
     * http://localhost:8085/alertByAlertmanager
     *
     * <p>路径保持不变（Alertmanager 的 receiver 配置不用改），行为从「只打日志」变成「落库 + 打点」：
     * 每次 webhook 里每条 alert 记一行 {@code alert_event}，值班的人再用 {@code /alert/ack} 确认。
     * 写库失败会抛 500，让 Alertmanager 重投——重复由 (fingerprint, starts_at) 唯一键收敛。
     */
    @RequestMapping("/alertByAlertmanager")
    public String alertByAlertmanager(@RequestBody(required = false) AlertmanagerPayload payload) {
        AlertReceiptService.Receipt receipt = alertReceiptService.receive(payload);
        log.info("alertmanager webhook: recorded={}, skipped={}", receipt.recorded(), receipt.skipped());
        return "alert ok";
    }
}
