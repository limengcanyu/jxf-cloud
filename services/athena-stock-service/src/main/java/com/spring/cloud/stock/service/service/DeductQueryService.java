package com.spring.cloud.stock.service.service;

import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.stock.service.dto.StockDeductQueryRequest;
import com.spring.cloud.stock.service.dto.StockDeductQueryResult;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 批量按幂等键查扣减结果，只读。
 *
 * <p>给订单侧的履约对账用：订单知道自己的 {@code order-<id>}，需要一次问清「扣了没有、扣了多少、
 * 记账了没有」。单条查会变成 N 次往返，所以按批来，一批最多 {@value #MAX_DEDUCT_NOS} 个号。</p>
 *
 * <p>刻意放在这里而不是对账包里：它是个普通读接口（`POST /stock/deduct/query`），
 * 与库存自己那套对账（`reconcile`）是两件事——一个对外、一个对内。</p>
 */
@Service
public class DeductQueryService {

    /**
     * 单批上限。调用方（订单对账）按同样大小切片，两边的数字在手册里写在一起。
     */
    public static final int MAX_DEDUCT_NOS = 200;

    /**
     * 幂等键长度上限，与 {@code stock_deduct.deduct_no} 的列宽一致。
     */
    private static final int MAX_DEDUCT_NO_LENGTH = 64;

    private final JdbcTemplate jdbcTemplate;

    public DeductQueryService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 查一批扣减记录，查不到的号不出现在结果里。
     *
     * @param request 请求体；{@code deductNos} 为空或超过上限都报 400
     */
    public StockDeductQueryResult query(StockDeductQueryRequest request) {
        List<String> deductNos = normalize(request);
        String placeholders = String.join(",", Collections.nCopies(deductNos.size(), "?"));
        String sql = "SELECT d.deduct_no, d.commodity_code, d.count, "
                + "EXISTS(SELECT 1 FROM stock_ledger l WHERE l.kind = 'OUT' AND l.ref_no = d.deduct_no) AS ledgered "
                + "FROM stock_deduct d WHERE d.deduct_no IN (" + placeholders + ")";
        List<StockDeductQueryResult.Item> items = jdbcTemplate.query(sql,
                (rs, rowNum) -> new StockDeductQueryResult.Item(rs.getString("deduct_no"),
                        rs.getString("commodity_code"), rs.getInt("count"), rs.getBoolean("ledgered")),
                deductNos.toArray());
        return new StockDeductQueryResult(items);
    }

    /**
     * 校验并去重：空白号直接 400（静默丢掉会让调用方以为查过了），重复号只留一个
     * （同一个号问两次没有意义，还会把 IN 列表撑长）。
     */
    private List<String> normalize(StockDeductQueryRequest request) {
        if (request == null || request.deductNos() == null || request.deductNos().isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "deductNos 不能为空");
        }
        if (request.deductNos().size() > MAX_DEDUCT_NOS) {
            throw new ApiException(HttpStatus.BAD_REQUEST,
                    "deductNos 一次最多 " + MAX_DEDUCT_NOS + " 个");
        }
        Set<String> unique = new LinkedHashSet<>();
        for (String deductNo : request.deductNos()) {
            if (!StringUtils.hasText(deductNo)) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "deductNos 里不能有空值");
            }
            String trimmed = deductNo.trim();
            if (trimmed.length() > MAX_DEDUCT_NO_LENGTH) {
                throw new ApiException(HttpStatus.BAD_REQUEST,
                        "deductNo 最长 " + MAX_DEDUCT_NO_LENGTH + " 个字符：" + trimmed);
            }
            unique.add(trimmed);
        }
        return new ArrayList<>(unique);
    }
}
