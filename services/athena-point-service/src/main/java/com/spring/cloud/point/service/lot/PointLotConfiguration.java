package com.spring.cloud.point.service.lot;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 批次配置始终生效：入账、扣减、调账都要建批/消批，与过期任务开关无关。
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(PointLotProperties.class)
public class PointLotConfiguration {
}
