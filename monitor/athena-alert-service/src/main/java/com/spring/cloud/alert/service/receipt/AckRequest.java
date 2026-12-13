package com.spring.cloud.alert.service.receipt;

/**
 * 确认请求。{@code by} 必填（谁在处理），{@code note} 可选——值班时最贵的是时间，不强制写原因。
 */
public record AckRequest(String fingerprint, String by, String note) {
}
