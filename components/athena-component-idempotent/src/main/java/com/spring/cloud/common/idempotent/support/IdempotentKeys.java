package com.spring.cloud.common.idempotent.support;

import java.lang.reflect.Method;

/**
 * 幂等键拼装：{@code {prefix}:p:{方法签名}:{摘要}} 与 {@code {prefix}:t:{token}}。
 * <p>
 * 方法签名参与 PARAM 键，保证同一业务值在不同接口之间互不干扰（同一订单号，下单和取消是两件事）。
 */
public final class IdempotentKeys {

    private IdempotentKeys() {
    }

    public static String paramKey(String prefix, Method method, String digest) {
        return prefix + ":p:" + method.getDeclaringClass().getName() + "#" + method.getName() + ":" + digest;
    }

    public static String tokenKey(String prefix, String token) {
        return prefix + ":t:" + token;
    }
}
