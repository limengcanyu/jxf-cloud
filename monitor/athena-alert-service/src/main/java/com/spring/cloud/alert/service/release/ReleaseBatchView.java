package com.spring.cloud.alert.service.release;

import java.util.List;

/**
 * 一批现在到哪了。
 *
 * @param batchNo      变更单号
 * @param expected     调用方给了 {@code applications} 时的应有服务数；没给时为 {@code null}
 *                     （不假装「这批只有上报过的这几个」）
 * @param reported     这批里真有记录的个数
 * @param failed       其中最近一条没过的个数
 * @param missing      给了清单却没记录的服务名；没给清单时为 {@code null}
 * @param applications 每个服务一条，顺序按调用方给的清单；没给清单时按入库倒序
 */
public record ReleaseBatchView(String batchNo, Integer expected, int reported, int failed, List<String> missing,
                               List<ReleaseBatchItem> applications) {
}
