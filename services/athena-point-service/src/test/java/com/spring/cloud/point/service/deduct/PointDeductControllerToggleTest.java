package com.spring.cloud.point.service.deduct;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/**
 * 扣减接口默认不存在：不配 {@code athena.point.deduct.enabled} 时控制器不装配。
 */
class PointDeductControllerToggleTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(PointDeductService.class, () -> mock(PointDeductService.class))
            .withUserConfiguration(PointDeductController.class);

    @Test
    @DisplayName("默认关闭：没有控制器 bean")
    void absentByDefault() {
        runner.run(context -> assertEquals(0, context.getBeanNamesForType(PointDeductController.class).length));
    }

    @Test
    @DisplayName("enabled=true 才装配")
    void presentWhenEnabled() {
        runner.withPropertyValues("athena.point.deduct.enabled=true")
                .run(context -> assertEquals(1, context.getBeanNamesForType(PointDeductController.class).length));
    }
}
