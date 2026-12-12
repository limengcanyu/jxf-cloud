package com.spring.cloud.gateway.filter;

import com.spring.cloud.gateway.support.RouteConnectTimeout;
import io.netty.channel.ChannelOption;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cloud.gateway.config.HttpClientProperties;
import org.springframework.cloud.gateway.filter.NettyRoutingFilter;
import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.web.server.ServerWebExchange;
import reactor.netty.http.client.HttpClient;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 给每条路由单独的连接超时。
 *
 * <p>SCG 只支持全局 {@code httpclient.connect-timeout}，per-route 只有响应超时。没有它，
 * 一条声明了 3 秒响应超时的路由在目标实例网络半瘫（SYN 有去无回）时仍要等满默认 30 秒——
 * 比它自己的超时还长 10 倍。</p>
 *
 * <p>实现方式是覆写 {@code getHttpClient}：父类已经把全局超时应用在注入的 client 上，
 * 这里再用 {@code option(CONNECT_TIMEOUT_MILLIS, …)} 复制一份改掉连接超时。
 * {@code Transport#option} 内部先 {@code duplicate()}，所以<b>不会污染共享实例</b>，
 * 且 {@code ConnectionProvider} 按引用拷贝，<b>连接池还是同一个</b>。</p>
 *
 * <p>其余逻辑（header 过滤、websocket、响应写回）全部沿用父类，
 * 这个子类只负责「换哪个 client」。</p>
 */
public class PerRouteConnectTimeoutRoutingFilter extends NettyRoutingFilter {

    private final HttpClientProperties properties;

    /**
     * 按毫秒缓存：同一个超时值只建一个客户端，避免每个请求都复制一份配置。
     */
    private final Map<Integer, HttpClient> clients = new ConcurrentHashMap<>();

    public PerRouteConnectTimeoutRoutingFilter(HttpClient httpClient,
                                               ObjectProvider<List<HttpHeadersFilter>> headersFiltersProvider,
                                               HttpClientProperties properties) {
        super(httpClient, headersFiltersProvider, properties);
        this.properties = properties;
    }

    @Override
    protected HttpClient getHttpClient(Route route, ServerWebExchange exchange) {
        HttpClient delegate = super.getHttpClient(route, exchange);
        RouteConnectTimeout.Resolved resolved = RouteConnectTimeout.resolve(route, properties.getConnectTimeout());
        if (!resolved.overridesGlobal()) {
            return delegate;
        }
        return clientFor(delegate, resolved.millis());
    }

    /**
     * 复制一份客户端并改连接超时，按毫秒缓存。
     *
     * <p>包可见是为了让测试能直接验证「同值复用、异值不同、原实例未变」，
     * 不用把整个 filter 流程跑一遍。</p>
     */
    HttpClient clientFor(HttpClient delegate, int millis) {
        return clients.computeIfAbsent(millis,
                key -> delegate.option(ChannelOption.CONNECT_TIMEOUT_MILLIS, key));
    }
}
