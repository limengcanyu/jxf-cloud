package com.spring.cloud.point.service.adjust;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/**
 * 高危写接口默认不该存在：不配 {@code athena.point.adjust.enabled} 时控制器类压根不装配。
 */
class PointAdjustControllerToggleTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(PointAdjustService.class, () -> mock(PointAdjustService.class))
            .withUserConfiguration(PointAdjustController.class);

    @Test
    @DisplayName("默认关闭：没有控制器 bean")
    void absentByDefault() {
        runner.run(context -> assertEquals(0, context.getBeanNamesForType(PointAdjustController.class).length));
    }

    @Test
    @DisplayName("enabled=true 才装配")
    void presentWhenEnabled() {
        runner.withPropertyValues("athena.point.adjust.enabled=true")
                .run(context -> assertEquals(1, context.getBeanNamesForType(PointAdjustController.class).length));
    }
}
