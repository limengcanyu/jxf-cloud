package com.spring.cloud.stock.service.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.spring.cloud.stock.service.entity.StockLedger;
import org.springframework.stereotype.Repository;

/**
 * 库存账本。插入撞 {@code uk_kind_ref} 即表示这一笔已经记过账。
 */
@Repository
public interface StockLedgerMapper extends BaseMapper<StockLedger> {

}
