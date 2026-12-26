package com.spring.cloud.order.support;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * 库存桩自检：在跑业务用例之前，先确认「配置里写的地址」和「本类的桩」是同一个人。
 *
 * <p>起因：order 模块有五个测试类各自起一个 JDK HttpServer 冒充库存服务，端口由 OS 随机分。
 * 一旦 {@code stock.service.url} 指向了别人的桩，请求会拿到 404，而 Feign 的 fallback 把它
 * 统一转成 503「下游服务暂不可用」——业务断言只会看到一句 503，看不出打错了端口。实测出现过
 * 一次：五条用例 0.05 秒内全变成 503，日志里 Feign 那行是 {@code 404 Not Found}，而 404 来自
 * 另一个只注册了 {@code /stock/deduct/query} 的桩。**503 把 404 盖住了**，这就是要防的。</p>
 *
 * <p>两条判据，缺一不可：</p>
 * <ol>
 *   <li>配置里的地址必须就是本类桩的端口（先比字符串，不等就把两个端口摆出来）；</li>
 *   <li>真发一次请求，响应头里必须带着本类的标记——端口相同还不够，万一桩被换掉了
 *       （同一个端口上更早停掉的桩、或别人用 SO_REUSEADDR 抢注），只有标记能说明是谁应答的。</li>
 * </ol>
 *
 * <p>不校验状态码 200：有的类故意让桩返回 500（降级用例），那是业务语义。这里只要
 * 「不是 404」——404 意味着没有 context 认这个路径，即打到了别人的桩。</p>
 */
public final class StockStubProbe {

    /** 每个桩在响应头里报自己名字，自检据此判断应答者。 */
    public static final String MARK_HEADER = "X-Athena-Stub";

    private static final String PROBE_BODY = "{\"probe\":\"stock-stub-self-check\"}";

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build();

    private StockStubProbe() {
    }

    /**
     * @param configuredUrl 被测服务拿到的 {@code stock.service.url}
     * @param stub          本类的桩
     * @param mark          本类桩的标记，会写进响应头 {@value #MARK_HEADER}
     * @param path          自检要打的路径（{@code /stock/deduct} 或 {@code /stock/deduct/query}）
     */
    public static void assertOurs(String configuredUrl, HttpServer stub, String mark, String path) {
        String own = "http://localhost:" + stub.getAddress().getPort();
        assertEquals(own, configuredUrl,
                "stock.service.url 指向的不是本类的桩：配置=" + configuredUrl + "，本类桩=" + own
                        + "。请求会打到别人的桩上拿 404，再被 fallback 变成 503");

        HttpRequest probe = HttpRequest.newBuilder(URI.create(configuredUrl + path))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(PROBE_BODY))
                .build();

        HttpResponse<String> response;
        try {
            response = CLIENT.send(probe, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            fail("自检请求没打到库存桩：" + configuredUrl + path + " -> " + e);
            return;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail("自检被中断：" + configuredUrl + path);
            return;
        }

        assertNotEquals(404, response.statusCode(),
                "自检 " + configuredUrl + path + " 拿到 404：这个端口上没有注册该路径的桩，"
                        + "配置指向了别人的桩。响应体=" + response.body());
        assertEquals(mark, response.headers().firstValue(MARK_HEADER).orElse(null),
                "自检 " + configuredUrl + path + " 应答的不是本类的桩：期望 " + mark
                        + "，实际 " + response.headers().firstValue(MARK_HEADER).orElse("（没有该响应头）"));
    }
}
