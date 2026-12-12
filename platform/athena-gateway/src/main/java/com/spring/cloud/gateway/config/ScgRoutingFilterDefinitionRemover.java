package com.spring.cloud.gateway.config;

import com.spring.cloud.gateway.filter.PerRouteConnectTimeoutRoutingFilter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.AbstractBeanDefinition;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.core.Ordered;
import org.springframework.core.PriorityOrdered;

/**
 * 把 SCG 自动配置注册的 {@code NettyRoutingFilter} 定义去掉，让位给
 * {@link PerRouteConnectTimeoutRoutingFilter}。
 *
 * <p>本来以为靠 {@code @ConditionalOnMissingBean} 就能顶掉它，实测不是：
 * SCG 5.0.5 的 {@code GatewayAutoConfiguration.NettyConfiguration#routingFilter} 只带
 * {@code @Bean} 与 {@code @ConditionalOnEnabledGlobalFilter}（{@code javap -v} 确认），
 * 没有任何「已存在就别建」的条件。于是自定义 bean 和它并存：同名时后者覆盖前者
 * （网关开着 {@code allow-bean-definition-overriding}），不同名时两个 filter 都跑一遍、请求被代理两次。</p>
 *
 * <p>所以必须显式删掉那一条定义。只删「工厂方法是 {@code routingFilter} 且工厂类是
 * {@code GatewayAutoConfiguration$NettyConfiguration}」的定义，换成别的版本、或用户自己写的同名 bean 都不动。</p>
 */
@Slf4j
public class ScgRoutingFilterDefinitionRemover implements BeanFactoryPostProcessor, PriorityOrdered {

    /**
     * SCG 自动配置里那个 bean 方法名。
     */
    private static final String SCG_FACTORY_METHOD = "routingFilter";

    /**
     * 只认这个装配类，版本升级换了包名就自然不删（宁可两个 filter 也别乱删别人的 bean）。
     */
    private static final String SCG_CONFIG_CLASS = "GatewayAutoConfiguration$NettyConfiguration";

    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) throws BeansException {
        if (!(beanFactory instanceof BeanDefinitionRegistry registry)) {
            return;
        }
        for (String name : beanFactory.getBeanDefinitionNames()) {
            BeanDefinition definition = beanFactory.getBeanDefinition(name);
            if (!isScgRoutingFilter(definition)) {
                continue;
            }
            registry.removeBeanDefinition(name);
            log.info("移除 SCG 默认路由过滤器定义 {}/{}.{}，改用 {}",
                    name, definition.getFactoryBeanName(), SCG_FACTORY_METHOD,
                    PerRouteConnectTimeoutRoutingFilter.class.getSimpleName());
        }
    }

    private static boolean isScgRoutingFilter(BeanDefinition definition) {
        if (!(definition instanceof AbstractBeanDefinition abstractDefinition)) {
            return false;
        }
        String factoryBean = abstractDefinition.getFactoryBeanName();
        return SCG_FACTORY_METHOD.equals(abstractDefinition.getFactoryMethodName())
                && factoryBean != null
                && factoryBean.contains(SCG_CONFIG_CLASS);
    }

    /**
     * 先于普通 BFPP 执行：本类不依赖别的 BFPP 结果，但要保证在 bean 实例化之前删干净。
     */
    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }
}
