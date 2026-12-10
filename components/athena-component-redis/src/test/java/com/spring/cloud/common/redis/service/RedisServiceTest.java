package com.spring.cloud.common.redis.service;

import com.spring.cloud.common.entity.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RedisServiceTest {

    @Mock
    private StringRedisTemplate stringRedisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    @InjectMocks
    private RedisService redisService;

    @BeforeEach
    void setUp() {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
    }

    @Test
    @DisplayName("写入字符串值")
    void valueSet() {
        redisService.valueSet("key", "value");

        verify(valueOperations).set("key", "value");
    }

    @Test
    @DisplayName("写入带过期时间的值")
    void valueSetWithTimeout() {
        redisService.valueSet("key", "value", 60, TimeUnit.SECONDS);

        verify(valueOperations).set("key", "value", 60, TimeUnit.SECONDS);
    }

    @Test
    @DisplayName("读取 JSON 并反序列化")
    void valueGet() {
        when(valueOperations.get("key")).thenReturn("{\"userId\":\"U000001\"}");

        User user = redisService.valueGet("key", User.class);

        assertEquals("U000001", user.getUserId());
    }

    @Test
    @DisplayName("键不存在时返回 null")
    void valueGetMissingKey() {
        when(valueOperations.get("key")).thenReturn(null);

        assertNull(redisService.valueGet("key", User.class));
    }
}
