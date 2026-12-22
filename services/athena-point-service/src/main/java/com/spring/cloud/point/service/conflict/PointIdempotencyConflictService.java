package com.spring.cloud.point.service.conflict;

import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.point.service.dto.PointIdempotencyConflictSummary;
import com.spring.cloud.point.service.dto.PointIdempotencyConflictView;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 冲突明细的只读查询。校验放 service：不起 web 容器也能测到 400 的行为。
 */
@Service
public class PointIdempotencyConflictService {

    private static final int DEFAULT_LIMIT = 20;

    private static final int MAX_LIMIT = 100;

    /**
     * 闭集：不做模糊匹配，写错了就是 400，而不是悄悄返回空列表。
     */
    private static final Set<String> KINDS = Set.of(PointIdempotencyConflictRecorder.KIND_DEDUCT,
            PointIdempotencyConflictRecorder.KIND_ADJUST, PointIdempotencyConflictRecorder.KIND_CREDIT);

    private final PointIdempotencyConflictRepository repository;

    public PointIdempotencyConflictService(PointIdempotencyConflictRepository repository) {
        this.repository = repository;
    }

    /**
     * 倒序一页冲突明细。
     *
     * @param kind     可选，{@code DEDUCT}/{@code ADJUST}/{@code CREDIT}
     * @param limit    单页条数，null 取 20，范围 1~100
     * @param beforeId 游标，只返回 {@code id < beforeId}；首页传 null
     */
    public PointIdempotencyConflictSummary conflicts(String kind, Integer limit, Long beforeId) {
        String type = normalizeKind(kind);
        int size = limit == null ? DEFAULT_LIMIT : limit;
        if (size < 1 || size > MAX_LIMIT) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "limit 取值范围 1~" + MAX_LIMIT);
        }
        if (beforeId != null && beforeId <= 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "beforeId 必须为正整数");
        }
        List<PointIdempotencyConflictView> rows = repository.recent(type, beforeId, size + 1);
        boolean hasMore = rows.size() > size;
        if (hasMore) {
            rows = new ArrayList<>(rows.subList(0, size));
        }
        return new PointIdempotencyConflictSummary(type, rows, hasMore);
    }

    private String normalizeKind(String kind) {
        if (!StringUtils.hasText(kind)) {
            return null;
        }
        String value = kind.trim().toUpperCase();
        if (!KINDS.contains(value)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "kind 只能取 " + KINDS);
        }
        return value;
    }
}
