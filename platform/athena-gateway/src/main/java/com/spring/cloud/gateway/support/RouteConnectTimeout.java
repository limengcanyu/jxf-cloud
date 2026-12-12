package com.spring.cloud.gateway.support;

import org.springframework.cloud.gateway.route.Route;

/**
 * 路由级连接超时的解析，规则与 {@code NettyRoutingFilter#getResponseTimeout} 对齐。
 *
 * <p>把它单独拿出来是因为这个判断有两处使用者：真正建客户端的
 * {@link com.spring.cloud.gateway.filter.PerRouteConnectTimeoutRoutingFilter}，和只读的
 * {@code /actuator/gateway-routes}。两处各写一遍必然走样。</p>
 *
 * <p>语义：metadata 里写了就以它为准（负数/非法值等于「不设超时」且不回退全局）；
 * 没写才用全局值；两处都没有就交给 Reactor Netty 的默认值。</p>
 */
public final class RouteConnectTimeout {

    /**
     * 与响应超时同一命名风格，单位毫秒。
     */
    public static final String METADATA_KEY = "connect-timeout";

    /**
     * 由配置决定。
     */
    public static final String SOURCE_METADATA = "metadata";

    /**
     * 由全局配置兜底。
     */
    public static final String SOURCE_GLOBAL = "global";

    /**
     * 两处都没配。
     */
    public static final String SOURCE_NONE = "none";

    /**
     * {@code millis} 为 {@code null} 表示「没有显式配置」，交给 Reactor Netty 默认（30s）；
     * 为 {@code 0} 表示「明确不设超时」（{@code CONNECT_TIMEOUT_MILLIS=0}）。
     */
    private RouteConnectTimeout() {
    }

    /**
     * 解析一条路由实际生效的连接超时。
     *
     * @param route        路由
     * @param globalMillis 全局 {@code httpclient.connect-timeout}，可空
     */
    public static Resolved resolve(Route route, Integer globalMillis) {
        if (route.getMetadata().containsKey(METADATA_KEY)) {
            Long millis = toLong(route.getMetadata().get(METADATA_KEY));
            if (millis != null && millis >= 0) {
                return new Resolved(millis.intValue(), SOURCE_METADATA);
            }
            // 负数与非法值：明确不要超时，且不回退全局——和响应超时一致
            return new Resolved(0, SOURCE_METADATA);
        }
        if (globalMillis != null) {
            return new Resolved(globalMillis, SOURCE_GLOBAL);
        }
        return new Resolved(null, SOURCE_NONE);
    }

    private static Long toLong(Object raw) {
        if (raw instanceof Number number) {
            return number.longValue();
        }
        if (raw == null) {
            return null;
        }
        try {
            return Long.parseLong(raw.toString().trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 解析结果：生效的毫秒数与来源。
     */
    public record Resolved(Integer millis, String source) {

        /**
         * 只有 source 是 metadata 时才需要自己换客户端；global 已经由 {@code HttpClientFactory} 应用过。
         */
        public boolean overridesGlobal() {
            return SOURCE_METADATA.equals(source);
        }
    }
}
