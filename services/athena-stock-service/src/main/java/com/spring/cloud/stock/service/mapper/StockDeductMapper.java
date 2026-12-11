package com.spring.cloud.stock.service.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.spring.cloud.stock.service.entity.StockDeduct;
import org.springframework.stereotype.Repository;

/**
 * 扣减幂等记录。插入撞唯一键即表示这次请求已经扣过。
 */
@Repository
public interface StockDeductMapper extends BaseMapper<StockDeduct> {

}
