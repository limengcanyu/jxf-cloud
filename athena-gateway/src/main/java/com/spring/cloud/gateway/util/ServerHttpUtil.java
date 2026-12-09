package com.spring.cloud.gateway.util;

import com.alibaba.fastjson2.JSON;
import com.spring.cloud.common.dto.Result;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;

/**
 * 直接写响应体，保持与服务端统一的 Result 结构。
 */
public class ServerHttpUtil {

    private ServerHttpUtil() {
    }

    public static Mono<Void> writeResponse(ServerWebExchange exchange, Result result) {
        ServerHttpResponse response = exchange.getResponse();
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        byte[] bytes = JSON.toJSONString(result).getBytes(StandardCharsets.UTF_8);
        DataBuffer dataBuffer = response.bufferFactory().wrap(bytes);
        return exchange.getResponse().writeWith(Flux.just(dataBuffer));
    }

}
