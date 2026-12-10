package com.spring.cloud.common.redis.config;

import com.spring.cloud.common.redis.service.RedisService;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.RedisTemplate;

@AutoConfiguration
@ConditionalOnClass(RedisTemplate.class)
@Import({RedisConfig.class, RedisService.class})
public class RedisAutoConfiguration {
}
