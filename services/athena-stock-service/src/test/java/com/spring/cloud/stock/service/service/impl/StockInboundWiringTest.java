package com.spring.cloud.stock.service.service.impl;

import java.lang.reflect.Method;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.Transactional;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 钉住入库那条链的**接线**：写路径必须在一个事务 bean 上，判断与回落不能在它里面。
 *
 * <p>为什么用反射断言而不是跑并发：这件事的失效方式是「合并成一个方法，看着更简洁」——
 * 自调用拿不到代理，{@code @Transactional} 静默失效，撞唯一键时 {@code UPDATE} 已经落盘、
 * 余额回不去，而单线程的用例永远测不出来（它根本不并发）。把结构本身钉住比测一次并发更可靠
 * （见 {@code docs/design/stock-inbound.md} 第 9 节）。</p>
 */
class StockInboundWiringTest {

    @Test
    @DisplayName("StockInboundWriter.write 必须是事务方法")
    void writerIsTransactional() {
        Method write = findWrite();
        assertNotNull(write.getAnnotation(Transactional.class),
                "写路径必须自己带 @Transactional：它要在撞键时整体回滚，余额一起回去");
    }

    @Test
    @DisplayName("StockServiceImpl.inbound 不能标事务：撞键后它还要回落去读一次")
    void serviceMethodIsNotTransactional() {
        Method inbound;
        try {
            inbound = StockServiceImpl.class.getMethod("inbound",
                    com.spring.cloud.stock.service.dto.StockInboundRequest.class);
        } catch (NoSuchMethodException e) {
            throw new AssertionError("StockServiceImpl 上找不到 inbound(StockInboundRequest)", e);
        }
        assertNull(inbound.getAnnotation(Transactional.class),
                "判断与回落不能包在事务里：catch 掉唯一键冲突后事务已是 rollback-only，提交时才炸");
    }

    private static Method findWrite() {
        for (Method method : StockInboundWriter.class.getDeclaredMethods()) {
            if ("write".equals(method.getName())) {
                return method;
            }
        }
        throw new AssertionError("StockInboundWriter 上找不到 write");
    }
}
