package com.spring.cloud.common.ratelimit.support;

import org.springframework.context.expression.MethodBasedEvaluationContext;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.ParameterNameDiscoverer;
import org.springframework.expression.Expression;
import org.springframework.expression.ExpressionParser;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.util.StringUtils;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 限流键解析：SpEL 求值 + SHA-256 摘要，避免手机号、用户 ID 明文进 Redis。
 * <p>
 * 与幂等组件的解析器各持一份：`components` 之间不允许互相依赖，抽公共层的代价大于 30 行重复。
 */
public class RateLimitKeyResolver {

    private static final int DIGEST_LENGTH = 32;

    private final ExpressionParser parser = new SpelExpressionParser();

    private final ParameterNameDiscoverer parameterNameDiscoverer = new DefaultParameterNameDiscoverer();

    private final Map<String, Expression> expressionCache = new ConcurrentHashMap<>();

    /**
     * 求值；表达式为空时返回空串，表示按接口全局限流。
     */
    public String resolve(String expression, Method method, Object[] args, Object target) {
        if (!StringUtils.hasText(expression)) {
            return "";
        }
        MethodBasedEvaluationContext context = new MethodBasedEvaluationContext(target, method, args, parameterNameDiscoverer);
        Expression cached = expressionCache.computeIfAbsent(method.toGenericString() + '#' + expression,
                key -> parser.parseExpression(expression));
        Object value = cached.getValue(context);
        return value == null ? "" : value.toString();
    }

    /**
     * SHA-256 前 32 位十六进制。
     */
    public String digest(String value) {
        try {
            MessageDigest messageDigest = MessageDigest.getInstance("SHA-256");
            byte[] hash = messageDigest.digest((value == null ? "" : value).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash).substring(0, DIGEST_LENGTH);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("当前 JDK 不支持 SHA-256", exception);
        }
    }
}
