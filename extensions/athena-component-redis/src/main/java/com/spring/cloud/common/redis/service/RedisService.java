package com.spring.cloud.common.redis.service;

import com.alibaba.fastjson2.JSON;
import com.spring.cloud.common.entity.User;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

@Slf4j
@Service
public class RedisService {
    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    public void valueSet(String key, String value) {
        stringRedisTemplate.opsForValue().set(key, value);
    }

    public void valueSet(String key, String value, long timeout, TimeUnit unit) {
        stringRedisTemplate.opsForValue().set(key, value, timeout, unit);
    }

    public <T> T valueGet(String key, Class<T> clz) {
        String value = stringRedisTemplate.opsForValue().get(key);
        return value == null ? null : JSON.parseObject(value, clz);
    }

    public User getUser(String userId) {
        return User.builder().userId(userId).username("rock").age(21).build();
    }

    public List<String> getUserRoles(String userId) {
        List<String> roles = new ArrayList<>();
        roles.add("ROLE1");
        roles.add("ROLE2");
        roles.add("ROLE3");
        return roles;
    }
}
