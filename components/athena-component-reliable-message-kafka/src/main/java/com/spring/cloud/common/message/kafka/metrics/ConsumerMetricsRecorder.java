package com.spring.cloud.common.message.kafka.metrics;

/**
 * 消费侧指标记录口。用接口而不是直接传 {@code MeterRegistry}，是为了让 micrometer 保持 optional：
 * 没装 micrometer 的服务注入 {@link #NOOP} 即可，监听器不用判断依赖是否存在。
 */
public interface ConsumerMetricsRecorder {

    /**
     * 什么都不做的实现，服务没引入 micrometer 时使用。
     */
    ConsumerMetricsRecorder NOOP = new ConsumerMetricsRecorder() {
        @Override
        public void processed(String consumer, long nanos) {
        }

        @Override
        public void duplicate(String consumer) {
        }

        @Override
        public void failed(String consumer) {
        }
    };

    /**
     * 业务真正执行了一次。
     *
     * @param nanos 处理耗时（含去重标记写入）
     */
    void processed(String consumer, long nanos);

    /**
     * 重复消息被去重表挡下，业务没有执行。
     */
    void duplicate(String consumer);

    /**
     * 业务抛异常，消息会被重投。
     */
    void failed(String consumer);
}
