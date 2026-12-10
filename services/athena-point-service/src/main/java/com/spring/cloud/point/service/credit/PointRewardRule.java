package com.spring.cloud.point.service.credit;

import java.math.BigDecimal;
import java.math.RoundingMode;
import org.springframework.stereotype.Component;

/**
 * 下单积分规则：每消费 1 元得 1 分，向下取整。
 *
 * <p>规则集中在这一个类里，改规则（比如满 100 元双倍）不用碰消费者和入账逻辑。
 */
@Component
public class PointRewardRule {

    /**
     * @param money 订单金额，可为 null（事件缺字段时由调用方决定是否放行）
     * @return 本次应入账积分，{@code <= 0} 表示不产生积分
     */
    public int reward(BigDecimal money) {
        if (money == null || money.signum() <= 0) {
            return 0;
        }
        return money.setScale(0, RoundingMode.DOWN).intValue();
    }
}
