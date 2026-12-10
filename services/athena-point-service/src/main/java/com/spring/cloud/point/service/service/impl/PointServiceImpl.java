package com.spring.cloud.point.service.service.impl;

import com.spring.cloud.point.service.credit.PointCreditRepository;
import com.spring.cloud.point.service.entity.Point;
import com.spring.cloud.point.service.mapper.PointMapper;
import com.spring.cloud.point.service.service.PointService;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * <p>
 *  服务实现类
 * </p>
 *
 * @author rock
 * @since 2022-07-29
 */
@Slf4j
@Service
public class PointServiceImpl extends ServiceImpl<PointMapper, Point> implements PointService {

    @Autowired
    private PointMapper pointMapper;

    @Autowired
    private PointCreditRepository pointCreditRepository;

    @Override
    public void increase(String pointCode, int count) {
        if (pointCode.equals("point-2")) {
            throw new RuntimeException("异常: 模拟业务异常: point branch exception");
        }

        // 账户不存在时原来会 NPE（selectOne 拿到 null），改成 upsert 后首次调用自动建账户
        pointCreditRepository.increaseBalance(pointCode, count);
    }

    /**
     * 先插流水再加余额，两件事在同一个本地事务里。
     * 流水撞唯一键说明这条消息已经入过账，直接返回 false，余额一次都不会多改。
     */
    @Transactional(rollbackFor = Exception.class)
    @Override
    public boolean creditOnce(String messageId, String pointCode, int count, Integer orderId) {
        if (!pointCreditRepository.insertFlow(messageId, pointCode, count, orderId)) {
            log.info("积分已入账，跳过重复消息：messageId={}, pointCode={}", messageId, pointCode);
            return false;
        }
        pointCreditRepository.increaseBalance(pointCode, count);
        log.info("积分入账：messageId={}, pointCode={}, count={}, orderId={}", messageId, pointCode, count, orderId);
        return true;
    }

}
