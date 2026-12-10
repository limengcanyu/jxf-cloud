package com.spring.cloud.common.util;

import lombok.extern.slf4j.Slf4j;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Slf4j
public class UUIDUtil {
    public static String getUUID() {
        try {
            TimeUnit.MILLISECONDS.sleep(1);
        } catch (InterruptedException e) {
            log.warn("生成 UUID 前的等待被中断", e);
            Thread.currentThread().interrupt();
        }
        return UUID.randomUUID().toString().replaceAll("-", "");
    }
}
