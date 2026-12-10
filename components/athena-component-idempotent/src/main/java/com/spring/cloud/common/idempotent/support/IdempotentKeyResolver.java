package com.spring.cloud.common.idempotent.support;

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
 * 幂等键解析：把注解上的 SpEL 求值成字符串，再摘要成固定长度。
 * <p>
 * 摘要而不是明文，是为了避免手机号、地址这类入参以明文躺在 Redis 里，同时把变长入参压成定长键。
 */
public class IdempotentKeyResolver {

    private static final int DIGEST_LENGTH = 32;

    private static final String ARG_DELIMITER = "|";

    private final ExpressionParser parser = new SpelExpressionParser();

    private final ParameterNameDiscoverer parameterNameDiscoverer = new DefaultParameterNameDiscoverer();

    private final Map<String, Expression> expressionCache = new ConcurrentHashMap<>();

    /**
     * 求值：表达式为空时退化为全部入参的文本串联；返回 null 表示表达式结果为空。
     */
    public String resolve(String expression, Method method, Object[] args, Object target) {
        if (!StringUtils.hasText(expression)) {
            if (args == null || args.length == 0) {
                return "";
            }
            return StringUtils.arrayToDelimitedString(args, ARG_DELIMITER);
        }
        MethodBasedEvaluationContext context = new MethodBasedEvaluationContext(target, method, args, parameterNameDiscoverer);
        Expression cached = expressionCache.computeIfAbsent(cacheKey(method, expression), key -> parser.parseExpression(expression));
        Object value = cached.getValue(context);
        return value == null ? null : value.toString();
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

    private String cacheKey(Method method, String expression) {
        return method.toGenericString() + '#' + expression;
    }
}
