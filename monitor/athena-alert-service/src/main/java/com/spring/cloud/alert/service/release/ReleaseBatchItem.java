package com.spring.cloud.alert.service.release;

import java.time.Instant;

/**
 * 一批里一个服务现在到哪了。
 *
 * @param application 服务名
 * @param state       {@link #STATE_OK} 这批里它最近一条成功 / {@link #STATE_FAILED} 最近一条失败 /
 *                    {@link #STATE_MISSING} 这批里没有它的记录
 * @param attempts    这批里它一共发了几次（重发过就大于 1，{@code missing} 是 0）——「改完重发」与
 *                    「一次就成」在只看最后一条时长得一样，这个数把它们分开
 * @param image       最后那次发布出去的镜像，{@code missing} 时为 {@code null}
 * @param revision    revision，可空
 * @param finishedAt  最后那次冒烟的结束时间，{@code missing} 时为 {@code null}
 * @param operator    发版的人，可空
 */
public record ReleaseBatchItem(String application, String state, int attempts, String image, String revision,
                               Instant finishedAt, String operator) {

    /** 这批里它最近一条是成功的。 */
    public static final String STATE_OK = "ok";

    /** 这批里它最近一条没过（重发过就以最后一次为准）。 */
    public static final String STATE_FAILED = "failed";

    /** 这批里根本没有它的记录——这才是「漏发」。 */
    public static final String STATE_MISSING = "missing";
}
