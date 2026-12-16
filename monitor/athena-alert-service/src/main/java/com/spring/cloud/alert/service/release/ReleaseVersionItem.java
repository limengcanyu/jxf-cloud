package com.spring.cloud.alert.service.release;

import java.time.Instant;

/**
 * 发布版本台账里的一行：某个镜像在窗口内发过几次、过没过、活了多久。
 * <p>
 * 只数发布（{@code kind=release}）；回滚不进来——回滚的 {@code image_tag} 是「撤回去之后跑的镜像」，
 * 混进来会得出「这个 tag 只发过 1 次」这种错觉。
 *
 * @param application     服务名（不传 application 时也带，前端不必分情况处理）
 * @param imageTag        镜像 tag（原样，含 registry 与 digest）
 * @param releases        窗口内这个镜像的发布次数
 * @param failed          其中冒烟失败的次数
 * @param firstFinishedAt 首次发布结束时间
 * @param lastFinishedAt  末次发布结束时间
 * @param lastOk          最近一次发布的结论
 * @param lastRevision    最近一次发布的 revision，可空（可直接喂 {@code --rolled-back-to}）
 */
public record ReleaseVersionItem(String application, String imageTag, int releases, int failed,
                                 Instant firstFinishedAt, Instant lastFinishedAt, boolean lastOk,
                                 String lastRevision) {
}
