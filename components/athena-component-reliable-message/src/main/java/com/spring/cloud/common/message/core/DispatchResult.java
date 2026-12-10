package com.spring.cloud.common.message.core;

/**
 * 一轮投递的统计结果。
 */
public record DispatchResult(int claimed, int sent, int retried, int dead) {

    public static DispatchResult empty() {
        return new DispatchResult(0, 0, 0, 0);
    }
}
