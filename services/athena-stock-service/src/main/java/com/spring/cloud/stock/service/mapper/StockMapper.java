package com.spring.cloud.stock.service.mapper;

import com.spring.cloud.stock.service.entity.Stock;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.springframework.stereotype.Repository;

/**
 * <p>
 *  Mapper 接口
 * </p>
 *
 * @author rock
 * @since 2022-07-29
 */
@Repository
public interface StockMapper extends BaseMapper<Stock> {

    /**
     * 原子扣减：把「读—改—写」压进一条 SQL，条件不满足时不影响任何行。
     *
     * <p>用 {@code count >= #{count}} 而不是先查再判，是为了让并发扣减在数据库行锁上排队，
     * 不会出现两个请求都读到 10、各自写回 4 的丢失更新。</p>
     *
     * @return 1 表示扣成功，0 表示库存不足或商品不存在
     */
    @Update("UPDATE stock_tbl SET count = count - #{count} "
            + "WHERE commodity_code = #{commodityCode} AND count >= #{count}")
    int deduct(@Param("commodityCode") String commodityCode, @Param("count") int count);

    /**
     * 原子补货：一条 SQL 加数，不需要读回再写回。
     *
     * <p>没有条件：补货不做上限判断（上限是业务规则，不是数据完整性）。商品不存在时
     * 这条 UPDATE 影响 0 行，调用方据此报 404，不会把新商品凭空插进来。</p>
     *
     * @return 1 表示加成功，0 表示商品不存在
     */
    @Update("UPDATE stock_tbl SET count = count + #{count} WHERE commodity_code = #{commodityCode}")
    int inbound(@Param("commodityCode") String commodityCode, @Param("count") int count);

    /**
     * 当前库存，商品不存在返回 null。只用于扣减失败后区分 404 与 409。
     */
    @Select("SELECT count FROM stock_tbl WHERE commodity_code = #{commodityCode}")
    Integer selectCountByCommodityCode(@Param("commodityCode") String commodityCode);

}
