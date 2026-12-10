package com.spring.cloud.common.util;

import com.alibaba.ttl.TransmittableThreadLocal;
import com.spring.cloud.common.entity.User;

public class ThreadContextUtil {

    private static final TransmittableThreadLocal<User> CONTEXT = new TransmittableThreadLocal<>();

    private ThreadContextUtil() {
    }

    public static void setUser(User user) {
        CONTEXT.set(user);
    }

    public static void clear() {
        CONTEXT.remove();
    }

    public static User getUser() {
        return CONTEXT.get();
    }
}
