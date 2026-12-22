package com.spring.cloud.alert.service.release;

import java.time.Instant;

/**
 * 按批查出来的一行（仓储层内部用，不直接对外）：只带回答「这批到哪了」需要的几列。
 *
 * @param id          自增主键；同一个服务在同一批里可能有几行，按它取最大的那条
 * @param application 服务名
 * @param ok          这条的冒烟结论
 * @param image       发布出去的镜像
 * @param revision    deployment revision
 * @param finishedAt  冒烟结束时间
 * @param operator    发版的人
 */
public record ReleaseBatchRow(long id, String application, boolean ok, String image, String revision,
                              Instant finishedAt, String operator) {
}
