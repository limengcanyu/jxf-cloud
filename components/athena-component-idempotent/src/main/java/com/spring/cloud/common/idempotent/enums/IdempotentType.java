package com.spring.cloud.common.idempotent.enums;

/**
 * 幂等模式。
 */
public enum IdempotentType {

    /**
     * 按参数去重：同一组参数在 TTL 内只允许成功执行一次。
     */
    PARAM,

    /**
     * 一次性令牌：令牌存在则消费并执行，不存在说明已用过或伪造。
     */
    TOKEN
}
