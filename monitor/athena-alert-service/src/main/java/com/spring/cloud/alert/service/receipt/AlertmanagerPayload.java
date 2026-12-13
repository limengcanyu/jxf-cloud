package com.spring.cloud.alert.service.receipt;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Alertmanager webhook v2 报文。只声明用得到的字段，其余（receiver / externalURL / truncatedAlerts 等）忽略，
 * Alertmanager 升版加字段时不会把整条请求解析失败。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record AlertmanagerPayload(String version,
                                  String status,
                                  String groupKey,
                                  List<Alert> alerts) {

    /**
     * 一条告警。{@code startsAt} 用来区分「同一告警的第几轮」，{@code fingerprint} 跨轮次不变。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Alert(String status,
                        Map<String, String> labels,
                        Map<String, String> annotations,
                        Instant startsAt,
                        Instant endsAt,
                        String fingerprint) {
    }
}
