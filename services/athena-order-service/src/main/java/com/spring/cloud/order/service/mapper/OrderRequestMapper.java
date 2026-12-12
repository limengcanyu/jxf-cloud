package com.spring.cloud.order.service.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.spring.cloud.order.service.entity.OrderRequest;
import org.springframework.stereotype.Repository;

/**
 * 下单请求幂等记录。插入撞唯一键即表示这次请求已经受理过。
 */
@Repository
public interface OrderRequestMapper extends BaseMapper<OrderRequest> {

}
