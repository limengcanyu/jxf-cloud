package com.spring.cloud.common.config;

import com.spring.cloud.common.advice.ResponseControllerAdvice;
import com.spring.cloud.common.filter.SecurityFilter;
import com.spring.cloud.common.interceptor.FeignAuthInterceptor;
import com.spring.cloud.common.interceptor.FeignRequestInterceptor;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Import;

/**
 * athena-common 自动装配入口，仅对 Servlet Web 应用生效（网关是 WebFlux，不会加载）。
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Import({WebMvcConfig.class, SecurityFilter.class, ResponseControllerAdvice.class,
        ThreadPoolConfiguration.class, FeignAuthInterceptor.class, FeignRequestInterceptor.class})
public class AthenaCommonAutoConfiguration {
}
