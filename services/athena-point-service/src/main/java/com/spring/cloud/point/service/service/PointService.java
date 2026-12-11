package com.spring.cloud.point.service.service;

import com.spring.cloud.point.service.dto.PointFlowSummary;
import com.spring.cloud.point.service.dto.PointLotSummary;
import com.spring.cloud.point.service.entity.Point;
import com.baomidou.mybatisplus.spring.service.IService;

/**
 * <p>
 *  服务类
 * </p>
 *
 * @author rock
 * @since 2022-07-29
 */
public interface PointService extends IService<Point> {

    void increase(String pointCode, int count);

    /**
     * 按消息入账：同一条 {@code messageId} 只加一次积分，重复调用返回 false。
     *
     * @param messageId 业务幂等键，如 {@code order-created:123}
     * @param pointCode 积分账户，下单场景为 userId
     * @param count     本次入账积分，必须为正
     * @param orderId   来源订单，人工补发时可为 null
     */
    boolean creditOnce(String messageId, String pointCode, int count, Integer orderId);

    /**
     * 查单个账户的余额与最近流水。
     *
     * @param pointCode 积分账户，必填，最长 64
     * @param limit     返回条数，null 取默认 20，合法范围 1~100
     */
    PointFlowSummary flows(String pointCode, Integer limit);

    /**
     * 查单个账户的积分批次：剩余明细 + 余额/批次合计/过期剩余汇总。
     *
     * @param pointCode      积分账户，必填，最长 64
     * @param limit          明细条数，null 取默认 50，合法范围 1~200
     * @param includeExpired 是否带上「已过期但仍有剩余」的批次，null 视为 false
     */
    PointLotSummary lots(String pointCode, Integer limit, Boolean includeExpired);

}
