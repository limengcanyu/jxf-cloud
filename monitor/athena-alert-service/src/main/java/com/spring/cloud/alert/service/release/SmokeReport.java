package com.spring.cloud.alert.service.release;

/**
 * 冒烟报告（scripts/smoke.sh --report 的 JSON）。只取监控需要的字段，
 * 其余（targets、results）忽略——报告的权威副本还在构建机的 logs/ 里。
 *
 * @param startedAt  开始时间，ISO-8601，可缺
 * @param finishedAt 结束时间，ISO-8601，必填
 * @param ok         总体结论，必填
 * @param assertions 断言计数，必填
 * @param requestNo  本次冒烟的下单请求号
 * @param orderId    本次冒烟下出来的订单号
 */
public record SmokeReport(String startedAt, String finishedAt, Boolean ok, Assertions assertions,
                          String requestNo, String orderId) {

    /**
     * @param passed 通过条数
     * @param failed 失败条数
     */
    public record Assertions(Integer passed, Integer failed) {
    }
}
