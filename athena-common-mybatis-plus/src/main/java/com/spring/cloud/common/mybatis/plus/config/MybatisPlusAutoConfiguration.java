package com.spring.cloud.common.mybatis.plus.config;

import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.context.annotation.Import;

@AutoConfiguration
@ConditionalOnClass(MybatisPlusInterceptor.class)
@Import(MybatisPlusConfig.class)
public class MybatisPlusAutoConfiguration {
}
