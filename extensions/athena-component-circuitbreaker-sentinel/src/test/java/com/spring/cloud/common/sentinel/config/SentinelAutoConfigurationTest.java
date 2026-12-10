package com.spring.cloud.common.sentinel.config;

import com.alibaba.csp.sentinel.slots.block.RuleConstant;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRule;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRuleManager;
import com.spring.cloud.common.sentinel.support.CircuitBreakerConflictGuard;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 自动装配测试：验证配置里的静态规则被真正注册到 Sentinel，而不是只绑定成属性。
 */
class SentinelAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(SentinelAutoConfiguration.class));

    @AfterEach
    void clearRules() {
        DegradeRuleManager.loadRules(Collections.emptyList());
    }

    @Test
    @DisplayName("配置文件里的规则注册到 DegradeRuleManager")
    void rulesRegistered() {
        runner.withPropertyValues(
                "athena.circuitbreaker.sentinel.rules[0].resource=athena-stock-service",
                "athena.circuitbreaker.sentinel.rules[0].grade=1",
                "athena.circuitbreaker.sentinel.rules[0].count=0.5",
                "athena.circuitbreaker.sentinel.rules[0].time-window=15",
                "athena.circuitbreaker.sentinel.rules[0].min-request-amount=5"
        ).run(context -> {
            assertThat(context).hasSingleBean(SentinelAutoConfiguration.DegradeRuleRegistrar.class);
            assertThat(context).hasSingleBean(CircuitBreakerConflictGuard.class);

            assertThat(DegradeRuleManager.getRules()).hasSize(1);
            DegradeRule rule = DegradeRuleManager.getRules().get(0);
            assertThat(rule.getResource()).isEqualTo("athena-stock-service");
            assertThat(rule.getGrade()).isEqualTo(RuleConstant.DEGRADE_GRADE_EXCEPTION_RATIO);
            assertThat(rule.getCount()).isEqualTo(0.5);
            assertThat(rule.getTimeWindow()).isEqualTo(15);
        });
    }

    @Test
    @DisplayName("没有配置规则时不注册，不报错")
    void noRulesNoop() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(SentinelAutoConfiguration.DegradeRuleRegistrar.class);
            assertThat(DegradeRuleManager.getRules()).isEmpty();
        });
    }

    @Test
    @DisplayName("enabled=false 时不做任何装配")
    void disabledByProperty() {
        runner.withPropertyValues("athena.circuitbreaker.sentinel.enabled=false").run(context -> {
            assertThat(context).doesNotHaveBean(SentinelAutoConfiguration.DegradeRuleRegistrar.class);
            assertThat(context).doesNotHaveBean(CircuitBreakerConflictGuard.class);
        });
    }

    @Test
    @DisplayName("慢调用规则会带上比例阈值")
    void slowCallRuleKeepsRatioThreshold() {
        runner.withPropertyValues(
                "athena.circuitbreaker.sentinel.rules[0].resource=athena-point-service",
                "athena.circuitbreaker.sentinel.rules[0].grade=0",
                "athena.circuitbreaker.sentinel.rules[0].count=800",
                "athena.circuitbreaker.sentinel.rules[0].slow-ratio-threshold=0.6"
        ).run(context -> {
            DegradeRule rule = DegradeRuleManager.getRules().get(0);
            assertThat(rule.getGrade()).isEqualTo(RuleConstant.DEGRADE_GRADE_RT);
            assertThat(rule.getCount()).isEqualTo(800);
            assertThat(rule.getSlowRatioThreshold()).isEqualTo(0.6);
        });
    }
}
