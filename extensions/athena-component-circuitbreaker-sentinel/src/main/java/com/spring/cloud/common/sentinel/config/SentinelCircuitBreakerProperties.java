package com.spring.cloud.common.sentinel.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * Sentinel 熔断配置，前缀 {@code athena.circuitbreaker.sentinel}。
 * <p>
 * 规则写在配置文件里，启动即注册，不依赖 Dashboard 或 Nacos；需要动态推送时再叠加数据源。
 */
@ConfigurationProperties(prefix = "athena.circuitbreaker.sentinel")
public class SentinelCircuitBreakerProperties {

    /**
     * 是否启用 Sentinel 熔断装配。
     */
    private boolean enabled = true;

    /**
     * 静态降级规则。
     */
    private List<Rule> rules = new ArrayList<>();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public List<Rule> getRules() {
        return rules;
    }

    public void setRules(List<Rule> rules) {
        this.rules = rules;
    }

    /**
     * 一条降级规则，字段含义与 `DegradeRule` 一致。
     */
    public static class Rule {

        /**
         * 资源名，与 Feign 客户端名或接口名一致。
         */
        private String resource;

        /**
         * 0 慢调用比例、1 异常比例、2 异常数。
         */
        private int grade = 1;

        /**
         * 阈值：grade=0 为最大响应时间（毫秒），grade=1 为比例（0-1），grade=2 为异常个数。
         */
        private double count = 0.5;

        /**
         * 熔断时长，单位秒。
         */
        private int timeWindow = 10;

        /**
         * 统计窗口内最小请求数。
         */
        private int minRequestAmount = 5;

        /**
         * 慢调用比例阈值，仅 grade=0 生效。
         */
        private double slowRatioThreshold = 1.0;

        /**
         * 统计窗口时长，单位毫秒。
         */
        private int statIntervalMs = 1000;

        public String getResource() {
            return resource;
        }

        public void setResource(String resource) {
            this.resource = resource;
        }

        public int getGrade() {
            return grade;
        }

        public void setGrade(int grade) {
            this.grade = grade;
        }

        public double getCount() {
            return count;
        }

        public void setCount(double count) {
            this.count = count;
        }

        public int getTimeWindow() {
            return timeWindow;
        }

        public void setTimeWindow(int timeWindow) {
            this.timeWindow = timeWindow;
        }

        public int getMinRequestAmount() {
            return minRequestAmount;
        }

        public void setMinRequestAmount(int minRequestAmount) {
            this.minRequestAmount = minRequestAmount;
        }

        public double getSlowRatioThreshold() {
            return slowRatioThreshold;
        }

        public void setSlowRatioThreshold(double slowRatioThreshold) {
            this.slowRatioThreshold = slowRatioThreshold;
        }

        public int getStatIntervalMs() {
            return statIntervalMs;
        }

        public void setStatIntervalMs(int statIntervalMs) {
            this.statIntervalMs = statIntervalMs;
        }
    }
}
