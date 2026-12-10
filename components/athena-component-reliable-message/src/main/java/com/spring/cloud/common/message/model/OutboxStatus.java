package com.spring.cloud.common.message.model;

/**
 * 本地消息状态：PENDING 待投递 → SENDING 投递中 → SENT 已投递；重试耗尽转 FAILED。
 */
public enum OutboxStatus {

    /**
     * 待投递，扫描器只会捞这个状态且已到下次重试时间的记录。
     */
    PENDING,

    /**
     * 已被某个实例抢占，投递中或投递中崩溃（超过 lock-timeout 可被回收）。
     */
    SENDING,

    /**
     * 投递成功，正常终态。
     */
    SENT,

    /**
     * 重试次数耗尽，需要人工介入，不再自动投递。
     */
    FAILED
}
