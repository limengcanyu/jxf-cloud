package com.spring.cloud.stock.service.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.spring.cloud.stock.service.entity.StockAdjust;
import org.springframework.stereotype.Repository;

/**
 * 人工调整凭据的 Mapper。{@code uk_adjust_no} 就是幂等键，不需要额外的查询方法。
 *
 * @author rock
 * @since 2026-12-24
 */
@Repository
public interface StockAdjustMapper extends BaseMapper<StockAdjust> {
}
