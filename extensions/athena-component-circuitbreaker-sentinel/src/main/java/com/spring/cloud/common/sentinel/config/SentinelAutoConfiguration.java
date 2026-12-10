package com.spring.cloud.common.sentinel.config;

import com.alibaba.csp.sentinel.slots.block.RuleConstant;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRule;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRuleManager;
import com.spring.cloud.common.sentinel.support.CircuitBreakerConflictGuard;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.util.CollectionUtils;

import java.util.ArrayList;
import java.util.List;

/**
 * Sentinel 熔断装配：启动时把配置里的静态规则注册到 {@link DegradeRuleManager}。
 * <p>
 * 不启用 Sentinel 的 Web 拦截与 Dashboard 推送，规则来源唯一（本配置），避免和 Nacos 数据源两套规则打架。
 */
@Slf4j
@AutoConfiguration
@ConditionalOnClass(DegradeRuleManager.class)
@ConditionalOnProperty(prefix = "athena.circuitbreaker.sentinel", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(SentinelCircuitBreakerProperties.class)
public class SentinelAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public CircuitBreakerConflictGuard circuitBreakerConflictGuard() {
        CircuitBreakerConflictGuard.verify(CircuitBreakerConflictGuard.class.getClassLoader());
        return CircuitBreakerConflictGuard.instance();
    }

    /**
     * 规则注册器：Bean 创建即完成注册，测试可以直接断言 {@code DegradeRuleManager.getRules()}。
     */
    @Bean
    @ConditionalOnMissingBean
    public DegradeRuleRegistrar degradeRuleRegistrar(SentinelCircuitBreakerProperties properties) {
        DegradeRuleRegistrar registrar = new DegradeRuleRegistrar(properties);
        registrar.register();
        return registrar;
    }

    /**
     * 把 {@link SentinelCircuitBreakerProperties.Rule} 翻译成 {@link DegradeRule}，全部注册。
     */
    public static class DegradeRuleRegistrar {

        private final SentinelCircuitBreakerProperties properties;

        public DegradeRuleRegistrar(SentinelCircuitBreakerProperties properties) {
            this.properties = properties;
        }

        public void register() {
            List<DegradeRule> rules = toRules();
            if (CollectionUtils.isEmpty(rules)) {
                log.info("未配置 Sentinel 降级规则，跳过注册");
                return;
            }
            DegradeRuleManager.loadRules(rules);
            log.info("已注册 Sentinel 降级规则 {} 条", rules.size());
        }

        public List<DegradeRule> toRules() {
            List<DegradeRule> rules = new ArrayList<>();
            for (SentinelCircuitBreakerProperties.Rule rule : properties.getRules()) {
                DegradeRule degradeRule = new DegradeRule(rule.getResource())
                        .setGrade(rule.getGrade())
                        .setCount(rule.getCount())
                        .setTimeWindow(rule.getTimeWindow())
                        .setMinRequestAmount(rule.getMinRequestAmount())
                        .setStatIntervalMs(rule.getStatIntervalMs());
                if (rule.getGrade() == RuleConstant.DEGRADE_GRADE_RT) {
                    degradeRule.setSlowRatioThreshold(rule.getSlowRatioThreshold());
                }
                rules.add(degradeRule);
            }
            return rules;
        }
    }
}
