package com.spring.cloud.alert.service.release;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.time.Duration;
import java.time.format.DateTimeFormatter;
import java.time.Instant;
import java.time.ZoneOffset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 发布记录端到端：真实 MySQL + 真实 HTTP，覆盖落库/查询/Gauge/校验拒绝。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.kafka.listener.auto-startup=false")
class ReleaseReportIntegrationTest {

    private static final MySQLContainer MYSQL = new MySQLContainer(DockerImageName.parse("mysql:8.4"))
            .withLabel("io.jxf.project", "jxf-cloud")
            .withDatabaseName("alert")
            .withUsername("test")
            .withPassword("test")
            .withUrlParam("connectTimeout", "5000")
            .withUrlParam("socketTimeout", "60000");

    static {
        MYSQL.start();
        initSchema();
    }

    @Value("${local.server.port}")
    private int port;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private MeterRegistry meterRegistry;

    @DynamicPropertySource
    static void overrides(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
    }

    @BeforeEach
    void clean() {
        jdbcTemplate.update("DELETE FROM release_record");
    }

    @Test
    @DisplayName("推一份通过的报告：落库、/release/last 字段一致、Gauge=1")
    void recordsSuccessfulRelease() {
        String body = postReport("order-service", report(true, 11, 0, "1001", at(3, 12, 0)));
        assertTrue(body.contains("\"code\":\"0\""), body);
        assertTrue(body.contains("\"orderId\":\"1001\""), body);

        String last = getLast("order-service");
        assertTrue(last.contains("\"ok\":true"), last);
        assertTrue(last.contains("\"passed\":11") && last.contains("\"failed\":0"), last);
        assertTrue(last.contains("\"requestNo\":\"smoke-1\""), last);
        assertEquals(1, count("SELECT COUNT(*) FROM release_record"));

        String metrics = get("/actuator/prometheus");
        assertTrue(metrics.lines().anyMatch(line -> line.startsWith("athena_release_smoke_ok{")
                && line.contains("service=\"order-service\"") && line.endsWith(" 1.0")), "Gauge 应为 1");
    }

    @Test
    @DisplayName("失败的报告：ok=false 落库，Gauge=0")
    void recordsFailedRelease() {
        postReport("order-service", report(false, 0, 8, "", at(3, 12, 5)));

        assertEquals(false, jdbcTemplate.queryForObject("SELECT smoke_ok FROM release_record", Boolean.class));
        assertEquals(8, jdbcTemplate.queryForObject("SELECT failed FROM release_record", Integer.class));
        String metrics = get("/actuator/prometheus");
        assertTrue(metrics.lines().anyMatch(line -> line.startsWith("athena_release_smoke_ok{")
                && line.contains("service=\"order-service\"") && line.endsWith(" 0.0")), "Gauge 应为 0");
    }

    @Test
    @DisplayName("operator 落库贯通：history 与 record 都看得到是谁发的，不传就是 null")
    void operatorRoundTrip() {
        String with = postReport("order-service", "logs/ticket.md", "registry/athena/order:1.4.0", "42",
                " zhang.san ", report(true, 11, 0, "1001", at(3, 12, 0)));
        assertEquals("zhang.san",
                jdbcTemplate.queryForObject("SELECT operator FROM release_record", String.class), with);

        assertTrue(get("/release/history?application=order-service").contains("\"operator\":\"zhang.san\""),
                "history 要能直接看到是谁发的，不然只能翻单子");
        long id = idOf(with);
        assertTrue(get("/release/record?id=" + id).contains("\"operator\":\"zhang.san\""));

        // 老调用方：不传这一项，读口是 null，而不是空串或「未知」
        postReport("point-service", report(true, 4, 0, "", at(3, 12, 10)));
        assertTrue(get("/release/last?application=point-service").contains("\"operator\":null"),
                "不传就留空，不能编一个名字出来");
        assertNull(jdbcTemplate.queryForObject(
                "SELECT operator FROM release_record WHERE application = 'point-service'", String.class));
    }

    @Test
    @DisplayName("operator 超长与换行 400：别让它变成 Data too long 的 500")
    void rejectsBadOperator() {
        String longOne = postReport("order-service", null, null, null, "o".repeat(129),
                report(true, 1, 0, "", at(3, 12, 0)));
        assertTrue(longOne.contains("\"code\":\"400\""), longOne);
        String newline = postReport("order-service", null, null, null, "zhang\nsan",
                report(true, 1, 0, "", at(3, 12, 0)));
        assertTrue(newline.contains("\"code\":\"400\""), newline);
        assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM release_record", Integer.class));
    }

    @Test
    @DisplayName("environment / trigger 贯通：库里、record、history 都看得到，回滚单也带")
    void environmentAndTriggerRoundTrip() {
        String with = postReport("order-service", "logs/ticket.md", "registry/athena/order:1.4.0", "42",
                "zhang.san", " athena-prod ", " ci/gitlab#1234 ",
                report(true, 11, 0, "1001", at(3, 12, 0)));
        assertEquals("athena-prod",
                jdbcTemplate.queryForObject("SELECT environment FROM release_record", String.class), with);
        assertEquals("ci/gitlab#1234",
                jdbcTemplate.queryForObject("SELECT trigger_note FROM release_record", String.class), with);

        long id = idOf(with);
        String detail = get("/release/record?id=" + id);
        assertTrue(detail.contains("\"environment\":\"athena-prod\""), detail);
        assertTrue(detail.contains("\"trigger\":\"ci/gitlab#1234\""), "带 # 的值要原样回读：" + detail);
        assertTrue(get("/release/history?application=order-service").contains("\"trigger\":\"ci/gitlab#1234\""),
                "history 每一行也要带，不然筛的时候就不知道筛的是什么");

        // 回滚单同样带：撤的时候也得知道是在哪个集群、怎么起的
        postRollback("order-service", null, "40", null, null, "zhang.san", "athena-staging", "cron");
        assertEquals("athena-staging", jdbcTemplate.queryForObject(
                "SELECT environment FROM release_record ORDER BY id DESC LIMIT 1", String.class));
        assertEquals("cron", jdbcTemplate.queryForObject(
                "SELECT trigger_note FROM release_record ORDER BY id DESC LIMIT 1", String.class));

        // 老调用方：不传这两项，读口是 null，而不是空串或「未知」
        postReport("point-service", report(true, 4, 0, "", at(3, 12, 10)));
        String last = getLast("point-service");
        assertTrue(last.contains("\"environment\":null"), last);
        assertTrue(last.contains("\"trigger\":null"), last);
        assertNull(jdbcTemplate.queryForObject(
                "SELECT environment FROM release_record WHERE application = 'point-service'", String.class));
    }

    @Test
    @DisplayName("/release/history?environment= / ?trigger=：各筛一层，空值不过滤，两个一起用要都对上")
    void historyFiltersByEnvironmentAndTrigger() {
        postReport("order-service", null, "registry/athena/order:1.4.0", "42", "zhang.san", "athena-prod",
                "ci/gitlab#1234", report(true, 11, 0, "1001", at(3, 12, 0)));
        postReport("order-service", null, "registry/athena/order:1.4.1", "43", "ci.bot", "athena-staging",
                "cron", report(true, 11, 0, "1002", at(3, 12, 5)));
        // 老调用方：这两项都没有
        postReport("order-service", report(true, 11, 0, "1003", at(3, 12, 10)));

        String prod = getWithEnvTrigger("/release/history?application=order-service", "athena-prod", null);
        assertEquals(1, occurrences(prod, "\"application\":\"order-service\""), "按环境筛只该剩一条：" + prod);
        assertTrue(prod.contains("\"environment\":\"athena-prod\""), prod);
        assertFalse(prod.contains("athena-staging"), "别的集群不该被带出来：" + prod);

        String ci = getWithEnvTrigger("/release/history?application=order-service", null, "ci/gitlab#1234");
        assertEquals(1, occurrences(ci, "\"application\":\"order-service\""),
                "带 # 的触发也要能精确命中：" + ci);
        assertTrue(ci.contains("\"trigger\":\"ci/gitlab#1234\""), ci);

        // 空值就是不过滤：三条都回来
        assertEquals(3, occurrences(get("/release/history?application=order-service&environment="),
                "\"application\":\"order-service\""), "空 environment 不过滤");
        assertEquals(3, occurrences(get("/release/history?application=order-service&trigger="),
                "\"application\":\"order-service\""), "空 trigger 不过滤");

        // 两个条件一起用：环境和触发对不上就是 0 条
        String both = getWithEnvTrigger("/release/history?application=order-service", "athena-prod", "cron");
        assertEquals(0, occurrences(both, "\"application\":\"order-service\""),
                "环境对、触发不对，就不该有任何一条：" + both);
    }

    @Test
    @DisplayName("stats / operator-stats 按环境筛：staging 的红不算进 prod 的成功率")
    void statsFiltersByEnvironment() {
        postReport("order-service", null, "registry/athena/order:1.4.0", "42", "zhang.san", "athena-prod",
                "ci", report(false, 0, 8, "", at(3, 12, 0)));
        postReport("order-service", null, "registry/athena/order:1.4.1", "43", "li.si", "athena-staging",
                "ci", report(true, 11, 0, "", at(3, 12, 5)));
        // 老调用方：没有环境这一项
        postReport("order-service", report(true, 11, 0, "", at(3, 12, 10)));

        String prod = rowOf(get("/release/stats?application=order-service&days=7&environment=athena-prod"),
                "order-service");
        assertTrue(prod.contains("\"releases\":1"), prod);
        assertTrue(prod.contains("\"failed\":1"), "prod 那次是红的：" + prod);
        assertTrue(prod.contains("\"successRate\":0.0"), "一次红就 0，不掺 staging 的绿：" + prod);

        String staging = rowOf(get("/release/stats?application=order-service&days=7&environment=athena-staging"),
                "order-service");
        assertTrue(staging.contains("\"releases\":1"), staging);
        assertTrue(staging.contains("\"failed\":0"), staging);
        assertTrue(staging.contains("\"successRate\":1.0"), staging);

        String all = rowOf(get("/release/stats?application=order-service&days=7"), "order-service");
        assertTrue(all.contains("\"releases\":3"), "不传环境就是全量：" + all);
        assertTrue(all.contains("\"failed\":1"), all);

        // 老记录（environment 为 NULL）在任何一个环境条件下都查不到，与 history 同一口径
        String nobody = get("/release/history?application=order-service&environment=athena-prod");
        assertEquals(1, occurrences(nobody, "\"application\":\"order-service\""), nobody);

        String ops = get("/release/operator-stats?application=order-service&days=7&environment=athena-prod");
        assertTrue(ops.contains("\"operator\":\"zhang.san\""), ops);
        assertFalse(ops.contains("li.si"), "别的环境的人不该出现：" + ops);
        assertTrue(get("/release/operator-stats?application=order-service&days=7").contains("li.si"),
                "不传环境时两个人都该在");

        assertTrue(get("/release/stats?application=order-service&days=7&environment=" +
                "e".repeat(121)).contains("\"code\":\"400\""), "超长照旧 400");
    }

    @Test
    @DisplayName("/release/history?operator=：只回这个人发的；没传人的记录不算进任何人的账")
    void historyFiltersByOperator() {
        postReport("order-service", null, "registry/athena/order:1.4.0", "42", "zhang.san",
                report(true, 11, 0, "1001", at(3, 12, 0)));
        postReport("order-service", null, "registry/athena/order:1.4.1", "43", "ci.bot",
                report(true, 11, 0, "1002", at(3, 12, 5)));
        // 老调用方：没有 operator 这一项
        postReport("order-service", report(true, 11, 0, "1003", at(3, 12, 10)));

        String mine = get("/release/history?application=order-service&operator=zhang.san");
        assertEquals(1, occurrences(mine, "\"application\":\"order-service\""),
                "按人筛只该剩一条：" + mine);
        assertTrue(!mine.contains("ci.bot"), "不能把别人的记录带出来：" + mine);
        assertTrue(!mine.contains("\"operator\":null"),
                "没传人的记录不该被算进某个人账上（NULL 匹配不到任何 operator 条件）：" + mine);

        String bot = get("/release/history?application=order-service&operator=ci.bot");
        assertEquals(1, occurrences(bot, "\"operator\":\"ci.bot\""), bot);

        // 空值 / 全空白当没传：三条都回来
        assertEquals(3, occurrences(get("/release/history?application=order-service&operator="),
                "\"application\":\"order-service\""), "空 operator 就是不过滤");
        // 全空白（trim 后为空）走的是 Service 层的归一化，单测里已按 times(2) 覆盖；
        // 这里不拼 %20 —— get() 传字符串会被 RestClient 再编码成 %2520，测的就不是这件事了

        // 和镜像一起用：两个条件都要在，缺一个就会多出别人的记录
        String both = get("/release/history?application=order-service&operator=zhang.san"
                + "&image=registry/athena/order:1.4.1");
        assertEquals(0, occurrences(both, "\"application\":\"order-service\""),
                "人不对、镜像也不对，就不该有任何一条：" + both);

        // 脏值走和上报同一套校验：换行 400，不是 500 也不是静默忽略。
        // 必须用 URI 对象拼：get() 传字符串会把 %0A 再编码成 %250A，服务端看到的是字面量，测不到校验
        String bad = RestClient.create()
                .get().uri(UriComponentsBuilder
                        .fromUriString("http://127.0.0.1:" + port + "/release/history")
                        .queryParam("operator", "zhang\nsan")
                        .encode().build().toUri())
                .retrieve().body(String.class);
        assertTrue(bad.contains("\"code\":\"400\""), "控制字符要在入口挡住：" + bad);
    }

    @Test
    @DisplayName("/release/history?batchNo=：只回这一批，行里也带批次号；没批次的记录不算进任何一批")
    void historyFiltersByBatch() {
        postReportInBatch("order-service", null, "CHG-20261222-01", "registry/athena/order:1.4.0", "42",
                report(true, 11, 0, "1001", at(3, 12, 0)));
        postReportInBatch("order-service", null, "CHG-20261222-01", "registry/athena/order:1.4.0", "42",
                report(true, 11, 0, "1002", at(3, 12, 5)));
        postReportInBatch("stock-service", null, "CHG-20261222-01", "registry/athena/stock:2.0.1", "7",
                report(false, 9, 2, "1003", at(3, 12, 10)));
        // 另一批，和没给批次的
        postReportInBatch("order-service", null, "CHG-20261220-02", "registry/athena/order:1.3.9", "41",
                report(true, 11, 0, "1004", at(3, 12, 15)));
        postReport("order-service", report(true, 11, 0, "1005", at(3, 12, 20)));

        String batch = get("/release/history?batchNo=CHG-20261222-01");
        assertEquals(3, occurrences(batch, "\"batchNo\":\"CHG-20261222-01\""),
                "这一批三条，别的批和不带批的一条都不能带出来：" + batch);
        assertTrue(!batch.contains("CHG-20261220-02"), "别批的记录不该混进来：" + batch);
        assertTrue(!batch.contains("\"batchNo\":null"), "没批次的记录匹配不到任何批次条件：" + batch);

        // 行里平时也带批次号：翻「最近几次」时能看出哪几条是同一批
        String all = get("/release/history?application=order-service");
        assertTrue(all.contains("\"batchNo\":\"CHG-20261222-01\""), "history 每一行都要带批次号：" + all);
        assertTrue(all.contains("\"batchNo\":null"), "没给批次的记录该是 null：" + all);

        // 和 application 一起用：两个条件都要对上
        String narrowed = get("/release/history?batchNo=CHG-20261222-01&application=stock-service");
        assertEquals(1, occurrences(narrowed, "\"application\":\"stock-service\""), narrowed);

        // 空值当没传：五条都回来
        assertEquals(5, occurrences(get("/release/history?batchNo="), "\"application\":"),
                "空 batchNo 就是不过滤");

        // 脏值走和上报同一套校验：换行 400
        String bad = RestClient.create()
                .get().uri(UriComponentsBuilder
                        .fromUriString("http://127.0.0.1:" + port + "/release/history")
                        .queryParam("batchNo", "CHG\n1")
                        .encode().build().toUri())
                .retrieve().body(String.class);
        assertTrue(bad.contains("\"code\":\"400\""), "控制字符要在入口挡住：" + bad);
    }

    @Test
    @DisplayName("两个服务的记录：/release/last 不带参数取全局最新，带参数各取各的")
    void latestIsPerApplicationAndGlobal() {
        postReport("order-service", report(true, 11, 0, "1001", at(3, 12, 0)));
        postReport("point-service", report(false, 3, 2, "", at(3, 12, 10)));

        assertTrue(getLast("order-service").contains("\"application\":\"order-service\""));
        assertTrue(getLast("point-service").contains("\"ok\":false"));
        String global = get("/release/last");
        assertTrue(global.contains("\"application\":\"point-service\""), "全局最近一条应为 point-service：" + global);
    }

    @Test
    @DisplayName("/release/last?environment=：发布单的「报告原文」不会指到另一个集群那条记录")
    void latestFiltersByEnvironment() {
        // 同一服务两台机器各发一次：prod 早、staging 晚。不筛环境时「最近一条」永远是 staging 的，
        // 于是 prod 的单子点开看到的是 staging 的报告——链接在，但指的是别人那一份。
        postReport("order-service", null, "registry/athena/order:1.3.0", "50", "zhang.san", "athena-prod",
                "ci", report(true, 5, 0, "", at(3, 12, 0)));
        postReport("order-service", null, "registry/athena/order:1.4.0", "51", "li.si", "athena-staging",
                "ci", report(false, 3, 2, "", at(3, 12, 5)));

        String last = getLast("order-service");
        assertTrue(last.contains("\"imageTag\":\"registry/athena/order:1.4.0\""),
                "不传环境仍是全局最近一条：" + last);

        String prod = get("/release/last?application=order-service&environment=athena-prod");
        assertTrue(prod.contains("\"imageTag\":\"registry/athena/order:1.3.0\""),
                "prod 只该看到自己那条：" + prod);
        assertTrue(prod.contains("\"ok\":true"), prod);
        assertFalse(prod.contains("order:1.4.0"), "不能把 staging 的记录带出来：" + prod);

        String staging = get("/release/last?application=order-service&environment=athena-staging");
        assertTrue(staging.contains("\"imageTag\":\"registry/athena/order:1.4.0\""), staging);

        // 老调用方没传环境（库里是 NULL）：按环境筛就是查不到，给 404 ——
        // 宁可让人知道自己这台机器没有记录，也不要给一份别的集群的报告
        postReport("point-service", report(true, 4, 0, "", at(3, 12, 9)));
        String none = get("/release/last?application=point-service&environment=athena-prod");
        assertTrue(none.contains("\"code\":\"404\""), "NULL 环境的记录匹配不到环境条件：" + none);

        // 上限仍是 400，在查库之前拦下
        String tooLong = get("/release/last?application=order-service&environment=" + "a".repeat(121));
        assertTrue(tooLong.contains("\"code\":\"400\""), tooLong);
    }

    @Test
    @DisplayName("/release/last 带报告原文：值班能直接看是哪几条断言红了")
    void latestCarriesReportJson() {
        postReport("order-service", report(false, 9, 2, "", at(3, 12, 0)));

        String last = getLast("order-service");
        assertTrue(last.contains("\"reportJson\""), last);
        assertTrue(last.contains("assertions"), "原文里要有断言明细：" + last);
    }

    @Test
    @DisplayName("/release/history：倒序、按服务过滤、limit 生效、没记录给空数组而不是 404")
    void historyIsNewestFirstAndFiltered() {
        postReport("order-service", report(true, 11, 0, "1001", at(3, 12, 0)));
        postReport("order-service", report(false, 9, 2, "", at(3, 12, 5)));
        postReport("order-service", report(false, 8, 3, "", at(3, 12, 10)));
        postReport("point-service", report(true, 4, 0, "", at(3, 12, 20)));

        String history = get("/release/history?application=order-service");
        assertTrue(history.contains("\"code\":\"0\""), history);
        assertEquals(3, occurrences(history, "\"application\":\"order-service\""));
        assertTrue(history.contains("\"ticketPath\":null"), "没传 ticketPath 的历史项该是 null：" + history);
        assertTrue(history.indexOf(at(3, 12, 10)) < history.indexOf(at(3, 12, 5)),
                "要按结束时间倒序：" + history);
        assertTrue(!history.contains("reportJson"), "历史摘要不带报告原文");
        assertTrue(!history.contains("point-service"), "按 application 过滤");

        String limited = get("/release/history?application=order-service&limit=2");
        assertEquals(2, occurrences(limited, "\"application\":\"order-service\""));

        String global = get("/release/history?limit=1");
        assertTrue(global.contains("point-service"), "全局混排取最新一条：" + global);

        String empty = get("/release/history?application=no-such-service");
        assertTrue(empty.contains("\"code\":\"0\"") && empty.contains("\"data\":[]"), empty);
    }

    @Test
    @DisplayName("ticketPath 落库并在 /release/last 回显；不传则为 null；含换行的路径 400")
    void ticketPathRoundTrip() {
        postReport("order-service", "logs/release-order-service.md", report(true, 11, 0, "1001",
                at(3, 12, 0)));

        assertEquals("logs/release-order-service.md",
                jdbcTemplate.queryForObject("SELECT ticket_path FROM release_record", String.class));
        assertTrue(getLast("order-service").contains("\"ticketPath\":\"logs/release-order-service.md\""),
                getLast("order-service"));

        jdbcTemplate.update("DELETE FROM release_record");
        postReport("order-service", report(true, 11, 0, "1002", at(3, 12, 1)));
        assertEquals(null, jdbcTemplate.queryForObject("SELECT ticket_path FROM release_record", String.class));
        assertTrue(getLast("order-service").contains("\"ticketPath\":null"), getLast("order-service"));

        assertTrue(postReport("order-service", "logs/a\nb.md", report(true, 1, 0, "1",
                at(3, 12, 2))).contains("\"code\":\"400\""));
        assertEquals(1, count("SELECT COUNT(*) FROM release_record"), "脏路径不许落库");
    }

    @Test
    @DisplayName("history 摘要也带 ticketPath：一次看全最近几次的发布单在哪")
    void historyCarriesTicketPath() {
        postReport("order-service", "logs/release-1.md", report(true, 11, 0, "1001", at(3, 12, 0)));
        postReport("order-service", "logs/release-2.md", report(false, 9, 2, "", at(3, 12, 5)));

        String history = get("/release/history?application=order-service");
        assertTrue(history.contains("\"ticketPath\":\"logs/release-2.md\""), history);
        assertTrue(history.contains("\"ticketPath\":\"logs/release-1.md\""), history);
        assertTrue(history.indexOf("logs/release-2.md") < history.indexOf("logs/release-1.md"),
                "倒序：最新的发布单路径在前：" + history);
    }

    @Test
    @DisplayName("回滚记录：kind=rollback 落库、/release/last 能查到、回滚 Gauge 有值而 smoke_ok 不动")
    void recordsRollback() {
        postReport("order-service", report(false, 0, 8, "", at(3, 12, 5)));

        String body = postRollback("order-service", "logs/rollback-order-service.md", "41");
        assertTrue(body.contains("\"code\":\"0\""), body);
        assertTrue(body.contains("\"kind\":\"rollback\""), body);

        assertEquals("rollback", jdbcTemplate.queryForObject(
                "SELECT kind FROM release_record ORDER BY id DESC LIMIT 1", String.class));
        assertTrue(jdbcTemplate.queryForObject(
                "SELECT report_json FROM release_record ORDER BY id DESC LIMIT 1", String.class)
                .contains("\"rolledBackTo\":\"41\""), "回滚到的版本要留在原文里");

        String last = getLast("order-service");
        assertTrue(last.contains("\"kind\":\"rollback\""), last);
        assertTrue(last.contains("\"ticketPath\":\"logs/rollback-order-service.md\""), last);

        String metrics = get("/actuator/prometheus");
        assertTrue(metrics.lines().anyMatch(line -> line.startsWith("athena_release_rollback_timestamp{")
                && line.contains("service=\"order-service\"")), "回滚 Gauge 要有值：" + metrics);
        assertTrue(metrics.lines().anyMatch(line -> line.startsWith("athena_release_smoke_ok{")
                && line.contains("service=\"order-service\"") && line.endsWith(" 0.0")),
                "回滚不许把 smoke_ok 改成 1（那个版本确实没过冒烟）");
    }

    @Test
    @DisplayName("image / revision 落库并在 /release/last 与 /release/history 回显；不传则都是 null")
    void imageAndRevisionRoundTrip() {
        postReport("order-service", null, "registry/athena/order:1.4.0", "42",
                report(true, 11, 0, "1001", at(3, 12, 0)));

        assertEquals("registry/athena/order:1.4.0", jdbcTemplate.queryForObject(
                "SELECT image_tag FROM release_record", String.class));
        assertEquals("42", jdbcTemplate.queryForObject("SELECT revision FROM release_record", String.class));
        String last = getLast("order-service");
        assertTrue(last.contains("\"imageTag\":\"registry/athena/order:1.4.0\""), last);
        assertTrue(last.contains("\"revision\":\"42\""), last);

        String history = get("/release/history?application=order-service");
        assertTrue(history.contains("\"imageTag\":\"registry/athena/order:1.4.0\""), history);

        jdbcTemplate.update("DELETE FROM release_record");
        postReport("order-service", null, null, null, report(true, 1, 0, "1002", at(3, 12, 1)));
        assertEquals(null, jdbcTemplate.queryForObject("SELECT image_tag FROM release_record", String.class));
        assertTrue(jdbcTemplate.queryForObject("SELECT revision FROM release_record", Object.class) == null,
                "不传 revision 就该是 null");
        String lastWithout = getLast("order-service");
        assertTrue(lastWithout.contains("\"imageTag\":null") && lastWithout.contains("\"revision\":null"),
                lastWithout);
    }

    @Test
    @DisplayName("image 含换行 400 且不落库；超长同样拒")
    void rejectsBadImageAndRevision() {
        String body = postReport("order-service", null, "registry/athena/order:1.4\n0", null,
                report(true, 1, 0, "1", at(3, 12, 0)));
        assertTrue(body.contains("\"code\":\"400\""), body);

        String tooLong = postReport("order-service", null, null, "4".repeat(65),
                report(true, 1, 0, "1", at(3, 12, 1)));
        assertTrue(tooLong.contains("\"code\":\"400\""), tooLong);
        assertEquals(0, count("SELECT COUNT(*) FROM release_record"), "脏数据一条都不许落");
    }

    @Test
    @DisplayName("回滚记录也带 image / revision：回滚后跑的是哪一版一目了然")
    void rollbackCarriesImageAndRevision() {
        postReport("order-service", report(false, 0, 8, "", at(3, 12, 5)));
        String body = postRollback("order-service", null, "41", "registry/athena/order:1.3.9", "43");
        assertTrue(body.contains("\"code\":\"0\""), body);

        assertTrue(jdbcTemplate.queryForObject(
                "SELECT image_tag FROM release_record ORDER BY id DESC LIMIT 1", String.class)
                .equals("registry/athena/order:1.3.9"));
        assertEquals("43", jdbcTemplate.queryForObject(
                "SELECT revision FROM release_record ORDER BY id DESC LIMIT 1", String.class));
        String last = getLast("order-service");
        assertTrue(last.contains("\"imageTag\":\"registry/athena/order:1.3.9\""), last);
        assertTrue(last.contains("\"revision\":\"43\""), last);
    }

    @Test
    @DisplayName("/release/versions：每个 tag 发过几次、过没过、活了多久；按末次时间倒序，可只查一个服务")
    void versionLedger() {
        postReport("order-service", null, "registry/athena/order:1.4.0", "40",
                report(false, 3, 2, "1", at(3, 12, 0)));
        postReport("order-service", null, "registry/athena/order:1.4.0", "41",
                report(true, 5, 0, "2", at(3, 12, 1)));
        postReport("order-service", null, "registry/athena/order:1.5.0", "42",
                report(true, 5, 0, "3", at(3, 12, 2)));
        postReport("point-service", null, "registry/athena/point:2.0.0", "7",
                report(true, 5, 0, "4", at(3, 12, 3)));

        String all = get("/release/versions?days=7");
        assertTrue(all.contains("\"imageTag\":\"registry/athena/order:1.4.0\",\"releases\":2,\"failed\":1"),
                "同一个 tag 的两条要合成一行：" + all);
        assertTrue(all.contains("\"lastRevision\":\"41\""), "revision 取最近一次的：" + all);
        // earlier：这一版前面还发过几个别的版本。1.4.0 是 order 的第一版，重发占的 r41 不算一版；
        // 1.5.0 前面有 1.4.0 → 1；point 是它自己的第一版 → 0，两个服务的位次各算各的
        assertTrue(all.contains("\"lastRevision\":\"41\",\"earlier\":0"), "最早那版 earlier=0：" + all);
        assertTrue(all.contains("\"lastRevision\":\"42\",\"earlier\":1"), "1.5.0 前面还有 1.4.0：" + all);

        // 三个 tag：order:1.5.0 在 12:02、order:1.4.0 在 12:01、point 在 12:03 → point 最前
        assertTrue(all.indexOf("registry/athena/point:2.0.0") < all.indexOf("registry/athena/order:1.5.0")
                && all.indexOf("registry/athena/order:1.5.0") < all.indexOf("registry/athena/order:1.4.0"),
                "按末次发布时间倒序：" + all);
        assertEquals(3, occurrences(all, "\"imageTag\":"), "两个服务的三个 tag：" + all);

        String order = get("/release/versions?application=order-service&days=7");
        assertEquals(2, occurrences(order, "\"imageTag\":"), order);
        assertTrue(!order.contains("point:2.0.0"), order);

        String bad = get("/release/versions?application=order%20service");
        assertTrue(bad.contains("\"code\":\"400\""), bad);
    }

    @Test
    @DisplayName("/release/versions 按环境筛：别的集群同一镜像的次数不并进来，位次也按这个集群编")
    void versionsFiltersByEnvironment() {
        // id 顺序：staging 先发了个 prod 没有的 1.3.5，然后 prod 连发 1.3.0 → 1.4.0，最后 staging 补发 1.4.0
        postReport("order-service", null, "registry/athena/order:1.3.5", "45", "li.si", "athena-staging",
                "ci", report(true, 5, 0, "", at(3, 12, 0)));
        postReport("order-service", null, "registry/athena/order:1.3.0", "50", "zhang.san", "athena-prod",
                "ci", report(true, 5, 0, "", at(3, 12, 1)));
        postReport("order-service", null, "registry/athena/order:1.4.0", "51", "zhang.san", "athena-prod",
                "ci", report(false, 3, 2, "", at(3, 12, 2)));
        // 同一个镜像 staging 也发过（成功）：不筛环境时 1.4.0 会被算成「发过 2 次、1 次失败」
        postReport("order-service", null, "registry/athena/order:1.4.0", "60", "li.si", "athena-staging",
                "ci", report(true, 5, 0, "", at(3, 12, 3)));

        String all = get("/release/versions?application=order-service&days=7");
        assertTrue(all.contains("\"imageTag\":\"registry/athena/order:1.4.0\",\"releases\":2,\"failed\":1"),
                "不传环境就是两台机器合起来：" + all);

        String prod = get("/release/versions?application=order-service&days=7&environment=athena-prod");
        assertEquals(2, occurrences(prod, "\"imageTag\":"), "prod 只有 1.3.0 与 1.4.0：" + prod);
        assertTrue(prod.contains("\"imageTag\":\"registry/athena/order:1.4.0\",\"releases\":1,\"failed\":1"),
                "1.4.0 在 prod 只发过 1 次：" + prod);
        // 位次也按 prod 的序列编：前面只有 1.3.0 一个；用全量序列会把 staging 的 1.3.5 算进来（变 2）
        assertTrue(prod.contains("\"lastRevision\":\"51\",\"earlier\":1"),
                "位次按 prod 的序列算：" + prod);
        assertFalse(prod.contains("order:1.3.5"), "只有 staging 发过的 1.3.5 不该出现：" + prod);

        String staging = get("/release/versions?application=order-service&days=7&environment=athena-staging");
        assertEquals(2, occurrences(staging, "\"imageTag\":"), staging);
        assertTrue(staging.contains("\"lastRevision\":\"60\",\"earlier\":1"),
                "staging 里 1.4.0 前面只有 1.3.5：" + staging);
        assertTrue(staging.contains("\"lastRevision\":\"45\",\"earlier\":0"), staging);
        assertFalse(staging.contains("order:1.3.0"), staging);

        // 上限仍是 400，在查库之前拦下
        String tooLong = get("/release/versions?application=order-service&environment=" + "a".repeat(121));
        assertTrue(tooLong.contains("\"code\":\"400\""), tooLong);
    }

    @Test
    @DisplayName("/release/stats 的 reboots：同一镜像连着发几次数得出来，别的服务不串")
    void statsCountsReboots() {
        postReport("order-service", null, "registry/athena/order:1.4.0", "40",
                report(true, 5, 0, "1", at(3, 12, 0)));
        postReport("order-service", null, "registry/athena/order:1.4.0", "41",
                report(true, 5, 0, "2", at(3, 12, 1)));
        postReport("order-service", null, "registry/athena/order:1.5.0", "42",
                report(true, 5, 0, "3", at(3, 12, 2)));
        postReport("point-service", null, "registry/athena/point:2.0.0", "7",
                report(true, 5, 0, "4", at(3, 12, 3)));

        String order = get("/release/stats?application=order-service&days=7");
        assertTrue(order.contains("\"reboots\":1"), "同一镜像连发两次 = 1：" + order);
        assertTrue(order.contains("\"releases\":3"), order);

        String all = get("/release/stats?days=7");
        assertTrue(all.contains("\"application\":\"order-service\""), all);
        assertTrue(all.contains("\"reboots\":0"), "另一个服务只有一条，是 0：" + all);
    }

    @Test
    @DisplayName("/release/history 能按镜像筛：同一个 tag 发过几次一目了然，老记录与不存在的不报错")
    void historyFiltersByImage() {
        postReport("order-service", null, "registry/athena/order:1.3.9", "39",
                report(true, 5, 0, "1", at(3, 12, 0)));
        postReport("order-service", null, "registry/athena/order:1.4.0", "40",
                report(false, 4, 1, "2", at(3, 12, 1)));
        postReport("order-service", null, "registry/athena/order:1.4.0", "41",
                report(true, 5, 0, "3", at(3, 12, 2)));
        postReport("payment-service", null, null, null, report(true, 5, 0, "4", at(3, 12, 3)));

        String hits = getWithImage("/release/history", "registry/athena/order:1.4.0");
        assertEquals(2, occurrences(hits, "\"imageTag\":\"registry/athena/order:1.4.0\""),
                "只回这个 tag 的两条：" + hits);
        assertTrue(!hits.contains("1.3.9") && !hits.contains("payment-service"),
                "别的 tag 与别的服务都不许混进来：" + hits);

        String one = getWithImage("/release/history?kind=release&limit=1", "registry/athena/order:1.4.0");
        assertEquals(1, occurrences(one, "\"imageTag\":\"registry/athena/order:1.4.0\""), one);

        String none = getWithImage("/release/history", "registry/athena/order:9.9.9");
        assertTrue(none.contains("\"code\":\"0\"") && none.contains("\"data\":[]"),
                "查不到就是空数组：" + none);

        String blank = getWithImage("/release/history", "   ");
        assertTrue(blank.contains("order-service") && blank.contains("payment-service"),
                "空白当没传，回到全部：" + blank);

        String bad = getWithImage("/release/history", "registry/athena/order:1.4\n0");
        assertTrue(bad.contains("\"code\":\"400\""), bad);
    }

    @Test
    @DisplayName("/release/history 带 kind：发布与回滚交替时一眼看出哪条是撤")
    void historyCarriesKind() {
        postReport("order-service", report(false, 0, 8, "", at(3, 12, 5)));
        postRollback("order-service", "logs/rollback-order-service.md", "41");

        String history = get("/release/history?application=order-service");
        assertEquals(1, occurrences(history, "\"kind\":\"rollback\""), history);
        assertEquals(1, occurrences(history, "\"kind\":\"release\""), history);
        assertTrue(history.indexOf("\"kind\":\"rollback\"") < history.indexOf("\"kind\":\"release\""),
                "回滚最晚发生，应排在前面：" + history);
    }

    @Test
    @DisplayName("/release/history 带 kind：只捞回滚单，复盘「这个服务撤过几次」不用自己翻")
    void historyFiltersByKind() {
        postReport("order-service", report(false, 0, 8, "", at(3, 12, 5)));
        postRollback("order-service", "logs/rollback-order-service.md", "41");

        String rollbacks = get("/release/history?application=order-service&kind=rollback");
        assertEquals(1, occurrences(rollbacks, "\"kind\":\"rollback\""), rollbacks);
        assertEquals(0, occurrences(rollbacks, "\"kind\":\"release\""), "只要回滚：" + rollbacks);
        assertTrue(rollbacks.contains("logs/rollback-order-service.md"), rollbacks);

        String releases = get("/release/history?application=order-service&kind=RELEASE");
        assertEquals(1, occurrences(releases, "\"kind\":\"release\""), releases);
        assertEquals(0, occurrences(releases, "\"kind\":\"rollback\""), "只要发布（大小写不敏感）：" + releases);

        assertTrue(get("/release/history?kind=deploy").contains("\"code\":\"400\""),
                "kind 拼错不许静默当成全部");
    }

    @Test
    @DisplayName("/release/history 带 sinceHours：只留窗口内的记录，非正数不限")
    void historyFiltersByWindow() {
        postReport("order-service", report(true, 11, 0, "1001",
                Instant.now().minus(Duration.ofHours(6)).toString()));
        postReport("order-service", report(false, 0, 8, "",
                Instant.now().minus(Duration.ofMinutes(5)).toString()));

        String all = get("/release/history?application=order-service");
        assertEquals(2, occurrences(all, "\"kind\":\"release\""), all);

        String recent = get("/release/history?application=order-service&sinceHours=1");
        assertEquals(1, occurrences(recent, "\"kind\":\"release\""), "6 小时前那条该被裁掉：" + recent);
        assertTrue(recent.contains("\"failed\":8"), "留下的应是 5 分钟前那条：" + recent);
        assertTrue(!recent.contains("\"passed\":11"), "6 小时前那条不许出现：" + recent);

        String old = get("/release/history?application=order-service&sinceHours=12");
        assertEquals(2, occurrences(old, "\"kind\":\"release\""), old);

        String unlimited = get("/release/history?application=order-service&sinceHours=0");
        assertEquals(2, occurrences(unlimited, "\"kind\":\"release\""), "非正数当不限：" + unlimited);
    }

    @Test
    @DisplayName("/release/record?id=：history 的 id 能接上详情，原文逐字带回")
    void recordByIdCarriesOriginalReport() {
        String body = report(false, 9, 2, "1001", at(2, 9, 30));
        postReport("order-service", "logs/ticket.md", body);

        String history = get("/release/history?application=order-service");
        assertTrue(history.contains("\"code\":\"0\""), history);
        Matcher matcher = Pattern.compile("\"id\":(?<id>\\d+)").matcher(history);
        assertTrue(matcher.find(), "历史每行要带 id，否则接不上详情：" + history);
        String id = matcher.group("id");

        String detail = get("/release/record?id=" + id);
        assertTrue(detail.contains("\"code\":\"0\""), detail);
        assertTrue(detail.contains("\"id\":" + id + ","), detail);
        assertTrue(detail.contains("\"failed\":2"), detail);

        // 原文按 JSON 字符串转义后再比对：换行变 \n、引号变 \"，逐字相等才算「原样」
        String escaped = body.replace("\"", "\\\"").replace("\n", "\\n");
        assertTrue(detail.contains("\"reportJson\":\"" + escaped + "\"}"),
                "reportJson 必须是上传原文，不是重新拼的：" + detail);

        assertTrue(get("/release/record?id=999999").contains("\"code\":\"404\""), "查不到是 404");
        assertTrue(get("/release/record?id=0").contains("\"code\":\"400\""), "id 非正数是 400 不是 404");
        assertTrue(get("/release/record?id=-3").contains("\"code\":\"400\""), "负数同 400");
        assertTrue(get("/release/record").contains("\"code\":\"400\""), "缺 id 也是 400");
    }

    @Test
    @DisplayName("报告体里 requestNo/orderId 超列宽：真库也返回 400 而不是 500，且一行都没写")
    void rejectsOversizedReportFields() {
        String tooLongRequestNo = postReport("order-service",
                report(true, 1, 0, "1001", "r".repeat(129), at(3, 12, 0)));
        assertTrue(tooLongRequestNo.contains("\"code\":\"400\""), "129 字符的请求号要 400：" + tooLongRequestNo);

        String tooLongOrderId = postReport("order-service",
                report(true, 1, 0, "o".repeat(65), "smoke-1", at(3, 12, 0)));
        assertTrue(tooLongOrderId.contains("\"code\":\"400\""), "65 字符的订单号要 400：" + tooLongOrderId);

        assertEquals(0, count("SELECT COUNT(*) FROM release_record"), "被拒的两份都不该落库");

        // 128 正好等于 VARCHAR(128)：既要写得进去，也要能按它原样查回来（写入/查询同一档）
        String exactly = "r".repeat(128);
        String ok = postReport("order-service", report(true, 1, 0, "1001", exactly, at(3, 12, 0)));
        assertTrue(ok.contains("\"code\":\"0\""), ok);
        assertTrue(get("/release/record?requestNo=" + exactly).contains("\"code\":\"0\""),
                "128 字符的请求号要能按 ?requestNo= 查回");
    }

    @Test
    @DisplayName("/release/record?requestNo=：只有请求号也能取，重发过取最近入库那份")
    void recordByRequestNo() {
        postReport("order-service", report(false, 9, 1, "1001", at(2, 9, 30)));
        assertTrue(get("/release/record?requestNo=smoke-1").contains("\"failed\":1"),
                "只有请求号也要能取到：" + get("/release/record?requestNo=smoke-1"));

        // 补传（同一请求号再写一份，结论不同）：两份都留，查要取最近入库那份
        postReport("order-service", report(false, 9, 4, "1001", at(2, 9, 30)));
        assertTrue(get("/release/record?requestNo=smoke-1").contains("\"failed\":4"),
                "同一 requestNo 取最近入库那份：" + get("/release/record?requestNo=smoke-1"));
        assertEquals(2, count("SELECT COUNT(*) FROM release_record"), "补传是新增不是覆盖");

        assertTrue(get("/release/record?requestNo=smoke-1&id=1").contains("\"code\":\"400\""),
                "两个坐标只能给一个");
        assertTrue(get("/release/record").contains("\"code\":\"400\""), "都不给也是 400");
        assertTrue(get("/release/record?requestNo=no-such").contains("\"code\":\"404\""), "查不到 404");
    }

    @Test
    @DisplayName("POST 回执带自增主键：release.sh 一条命令就能点开「刚发的那份」")
    void reportResponseCarriesId() {
        String body = report(false, 3, 1, "1002", at(2, 10, 0));
        String response = postReport("order-service", body);
        assertTrue(response.contains("\"code\":\"0\""), response);
        Matcher matcher = Pattern.compile("\"id\":(?<id>\\d+)").matcher(response);
        assertTrue(matcher.find(), "回执要带自增主键，否则调用方只能再猜最近一条：" + response);
        long id = Long.parseLong(matcher.group("id"));

        Long stored = jdbcTemplate.queryForObject("SELECT id FROM release_record WHERE id = ?", Long.class, id);
        assertEquals(id, stored.longValue(), "回执里的 id 必须就是刚落库那一行");

        String detail = get("/release/record?id=" + id);
        assertTrue(detail.contains("\"failed\":1"), "拿回执里的 id 要能直接取到这份报告：" + detail);

        String rollback = postRollback("order-service", null, "41");
        assertTrue(Pattern.compile("\"id\":\\d+").matcher(rollback).find(), "回滚回执同样带 id：" + rollback);
    }

    @Test
    @DisplayName("发布被回滚后，详情上能直接看到是哪张回滚单、滚回哪个版本")
    void detailCarriesRollbackRef() {
        long releaseId = idOf(postReport("order-service", report(true, 11, 0, "1001", at(2, 9, 30))));
        long rollbackId = idOf(postRollback("order-service", "logs/ticket-rollback.md",
                "registry/athena/order:1.3.0"));

        String detail = get("/release/record?id=" + releaseId);
        assertTrue(detail.contains("\"rolledBackBy\":{\"id\":" + rollbackId), detail);
        assertTrue(detail.contains("\"rolledBackTo\":\"registry/athena/order:1.3.0\""),
                "滚回哪个版本要从回滚单的原文里捞出来：" + detail);

        assertTrue(get("/release/record?id=" + rollbackId).contains("\"rolledBackBy\":null"),
                "回滚单自己不会「被回滚」");
        assertTrue(get("/release/last?application=order-service").contains("\"rolledBackBy\":null"),
                "最近一条是那张回滚单，它的 rolledBackBy 也是 null");
    }

    @Test
    @DisplayName("快速回滚指标：发出去五分钟就撤就有值，活够三天才撤的服务不建这条 series")
    void marksFastRollback() {
        String fiveMinutesAgo = DateTimeFormatter.ISO_INSTANT.format(Instant.now().minusSeconds(300));
        postReport("fast-service", report(true, 11, 0, "1001", fiveMinutesAgo));
        postRollback("fast-service", null, "registry/athena/fast:0.9.0");

        Gauge fast = meterRegistry.find("athena.release.rollback.fast.timestamp")
                .tag("service", "fast-service").gauge();
        assertNotNull(fast, "五分钟就被撤了，应该有这条 series");
        assertTrue(fast.value() > 0, "值是回滚的 epoch 秒：" + fast.value());

        // 同一张表里再造一个「活了三天才撤」的服务：次数照旧算，但指标不该被它点亮
        postReport("slow-service", report(true, 11, 0, "2001", at(2, 9, 0)));
        postRollback("slow-service", null, "registry/athena/slow:0.8.0");
        // 发布记录进来时这条 series 就被注册了（四条 Gauge 一起建），所以这里不是「没有 series」而是「没有值」：
        // NaN 在 Prometheus 侧不产生有效样本，time() - NaN 恒 false，告警不会误响；写成 0 则会恒真。
        Gauge slow = meterRegistry.find("athena.release.rollback.fast.timestamp")
                .tag("service", "slow-service").gauge();
        assertNotNull(slow, "发过一版就会注册这条 series");
        assertTrue(Double.isNaN(slow.value()), "活够了才撤不该加值：" + slow.value());
    }

    @Test
    @DisplayName("回滚到台账里没发过的版本：Gauge 点亮；按 revision 或镜像 tag 认得出的都不亮")
    void marksUnknownRollbackTarget() {
        postReport("unknown-target-service", null, "registry/athena/unknown-target:1.4.0", "43",
                report(true, 11, 0, "1001", Instant.now().minus(Duration.ofHours(1)).toString()));
        postRollback("unknown-target-service", null, "41");

        Gauge unknown = meterRegistry.find("athena.release.rollback.unknown.version.timestamp")
                .tag("service", "unknown-target-service").gauge();
        assertNotNull(unknown, "41 没在这个服务发过，应该点亮这条 series");
        assertTrue(unknown.value() > 0, "值是回滚的 epoch 秒：" + unknown.value());

        // 按 revision 认得出：发过的 7
        postReport("known-revision-service", null, "registry/athena/known-revision:1.3.0", "7",
                report(true, 11, 0, "2001", Instant.now().minus(Duration.ofHours(1)).toString()));
        postRollback("known-revision-service", null, "7");
        Gauge knownRevision = meterRegistry.find("athena.release.rollback.unknown.version.timestamp")
                .tag("service", "known-revision-service").gauge();
        assertNotNull(knownRevision, "回滚单进来就注册了这条 series");
        assertTrue(Double.isNaN(knownRevision.value()), "revision 7 发过，不该亮灯：" + knownRevision.value());

        // 按镜像 tag 也认得出
        postReport("known-image-service", null, "registry/athena/known-image:1.3.0", "9",
                report(true, 11, 0, "3001", Instant.now().minus(Duration.ofHours(1)).toString()));
        postRollback("known-image-service", null, "registry/athena/known-image:1.3.0");
        Gauge knownImage = meterRegistry.find("athena.release.rollback.unknown.version.timestamp")
                .tag("service", "known-image-service").gauge();
        assertNotNull(knownImage);
        assertTrue(Double.isNaN(knownImage.value()), "image_tag 命中也是发过的：" + knownImage.value());
    }

    @Test
    @DisplayName("回滚目标核对率：命中/查不到/没填三种单子分开数，查不到多的服务排前面")
    void rollbackTargetsCountHitMissAndUnchecked() {
        postReport("target-check-service", null, "registry/athena/target-check:1.4.0", "7",
                report(true, 11, 0, "4001", Instant.now().minus(Duration.ofHours(2)).toString()));
        postRollback("target-check-service", null, "7");
        postRollback("target-check-service", null, "41");
        postRollback("target-check-service", null, null);

        postRollback("miss-only-service", null, "91");
        postRollback("miss-only-service", null, "92");

        postRollback("unchecked-only-service", null, null);

        String json = get("/release/rollback-targets?days=7");
        String hit = rowOf(json, "target-check-service");
        assertTrue(hit.contains("\"rollbacks\":3"), hit);
        assertTrue(hit.contains("\"checked\":2"), hit);
        assertTrue(hit.contains("\"known\":1"), "revision 7 发过，那次算命中：" + hit);
        assertTrue(hit.contains("\"unknown\":1"), "41 没发过，那次算查不到：" + hit);
        assertTrue(hit.contains("\"unfilled\":1"), "第三条没填目标，单独记在 unfilled：" + hit);
        assertFalse(hit.contains("\"lastUnfilledAt\":null"), "漏填那次要留下时间：" + hit);
        assertTrue(hit.contains("\"hitRate\":0.5"), hit);
        assertFalse(hit.contains("\"lastUnknownAt\":null"), "查不到的那次要留下时间：" + hit);

        String unchecked = rowOf(json, "unchecked-only-service");
        assertTrue(unchecked.contains("\"checked\":0"), unchecked);
        assertTrue(unchecked.contains("\"unfilled\":1"), "这条只撤了一次、没填目标：" + unchecked);
        assertFalse(unchecked.contains("\"lastUnfilledAt\":null"), "它只有那一次，就是最近一次：" + unchecked);
        assertTrue(unchecked.contains("\"hitRate\":null"), "没核对过就没有命中率：" + unchecked);

        assertTrue(json.indexOf("miss-only-service") < json.indexOf("target-check-service"),
                "查不到两次的排最前：" + json);
        assertTrue(json.indexOf("target-check-service") < json.indexOf("unchecked-only-service"),
                "核对通过的排在没核对的之前：" + json);
    }

    @Test
    @DisplayName("/release/rollback-targets 按环境筛：别的集群漏填不拉低核对率，跨度位次也按这个集群编")
    void rollbackTargetsFiltersByEnvironment() {
        postReport("env-target-service", null, "registry/athena/env-target:1.3.0", "50", "zhang.san", "athena-prod",
                "ci", report(true, 11, 0, "6001", Instant.now().minus(Duration.ofHours(4)).toString()));
        postReport("env-target-service", null, "registry/athena/env-target:1.4.0", "51", "zhang.san", "athena-prod",
                "ci", report(true, 11, 0, "6002", Instant.now().minus(Duration.ofHours(3)).toString()));
        // prod 这次填了目标 → 核对命中、跨度 1
        postRollback("env-target-service", null, "50", "registry/athena/env-target:1.4.0", "51",
                "zhang.san", "athena-prod", "ci");
        // staging 这次没填目标 → 不传环境时会把 unfilled 记到同一行
        postRollback("env-target-service", null, null, null, null, "li.si", "athena-staging", "ci");

        String all = rowOf(get("/release/rollback-targets?application=env-target-service&days=7"), "env-target-service");
        assertTrue(all.contains("\"rollbacks\":2"), "不传环境就是两台机器合起来：" + all);
        assertTrue(all.contains("\"unfilled\":1"), all);

        String prod = rowOf(get("/release/rollback-targets?application=env-target-service&days=7"
                + "&environment=athena-prod"), "env-target-service");
        assertTrue(prod.contains("\"rollbacks\":1"), "prod 只撤过一次：" + prod);
        assertTrue(prod.contains("\"unfilled\":0"), "staging 漏填不算到 prod 头上：" + prod);
        assertTrue(prod.contains("\"hitRate\":1.0"), prod);
        assertTrue(prod.contains("\"maxHops\":1"), "退到上一版 = 1 个位次：" + prod);

        String staging = rowOf(get("/release/rollback-targets?application=env-target-service&days=7"
                + "&environment=athena-staging"), "env-target-service");
        assertTrue(staging.contains("\"rollbacks\":1"), staging);
        assertTrue(staging.contains("\"unfilled\":1"), staging);
        assertTrue(staging.contains("\"hitRate\":null"), "一次都没核对过：" + staging);

        String tooLong = get("/release/rollback-targets?application=env-target-service&environment="
                + "a".repeat(121));
        assertTrue(tooLong.contains("\"code\":\"400\""), tooLong);
    }

    @Test
    @DisplayName("回滚跨度：连发四版后滚回第二版，maxHops 是 2；滚到没发过的版本算不出跨度")
    void rollbackSpansAcrossVersions() {
        String[] revisions = {"61", "62", "63", "64"};
        String[] images = {"registry/athena/span:1.0.0", "registry/athena/span:1.1.0",
                "registry/athena/span:1.2.0", "registry/athena/span:1.3.0"};
        for (int i = 0; i < revisions.length; i++) {
            postReport("span-service", null, images[i], revisions[i],
                    report(true, 11, 0, "500" + i, Instant.now().minus(Duration.ofHours(4 - i)).toString()));
        }
        postRollback("span-service", null, "62");

        postReport("no-span-service", null, "registry/athena/no-span:1.0.0", "7",
                report(true, 11, 0, "5101", Instant.now().minus(Duration.ofHours(1)).toString()));
        postRollback("no-span-service", null, "99");

        String json = get("/release/rollback-targets?days=7");
        assertTrue(rowOf(json, "span-service").contains("\"maxHops\":2"),
                "64 撤到 62 跳过了 63：" + rowOf(json, "span-service"));
        assertTrue(rowOf(json, "no-span-service").contains("\"maxHops\":null"),
                "99 没发过，算不出跨度：" + rowOf(json, "no-span-service"));
        assertTrue(rowOf(json, "span-service").contains("\"lastUnfilledAt\":null"),
                "回滚都填了目标，没有漏填时间：" + rowOf(json, "span-service"));
    }

    @Test
    @DisplayName("一次退回三版：回滚落库那一刻点亮「回滚跨度」时间戳；只退一版连 series 都不建")
    void wideRollbackLightsTimestamp() {
        String[] revisions = {"61", "62", "63", "64"};
        String[] images = {"registry/athena/wide:1.0.0", "registry/athena/wide:1.1.0",
                "registry/athena/wide:1.2.0", "registry/athena/wide:1.3.0"};
        for (int i = 0; i < revisions.length; i++) {
            postReport("wide-rollback-service", null, images[i], revisions[i],
                    report(true, 11, 0, "520" + i, Instant.now().minus(Duration.ofHours(4 - i)).toString()));
        }
        postRollback("wide-rollback-service", null, "61");

        postReport("narrow-rollback-service", null, "registry/athena/narrow:1.0.0", "81",
                report(true, 11, 0, "5300", Instant.now().minus(Duration.ofHours(2)).toString()));
        postReport("narrow-rollback-service", null, "registry/athena/narrow:1.1.0", "82",
                report(true, 11, 0, "5301", Instant.now().minus(Duration.ofHours(1)).toString()));
        postRollback("narrow-rollback-service", null, "81");

        Gauge wide = meterRegistry.find("athena.release.rollback.wide.timestamp")
                .tag("service", "wide-rollback-service").gauge();
        assertNotNull(wide, "64 一把退回 61 跳了三个版本，该点亮");
        assertEquals(Instant.now().getEpochSecond(), wide.value(), 120);

        Gauge narrow = meterRegistry.find("athena.release.rollback.wide.timestamp")
                .tag("service", "narrow-rollback-service").gauge();
        assertNotNull(narrow, "有记录就六条 Gauge 一起建，这条不是「没有 series」而是一直是 NaN");
        assertTrue(Double.isNaN(narrow.value()), "只退一版是很普通的操作，不点亮");
    }

    @Test
    @DisplayName("lastHops 只认窗口内最近一次回滚：先退三版、后只退一版，maxHops 仍是 3")
    void rollbackLastHopsIsTheLatestOne() {
        String[] revisions = {"71", "72", "73", "74"};
        String[] images = {"registry/athena/last-hop:1.0.0", "registry/athena/last-hop:1.1.0",
                "registry/athena/last-hop:1.2.0", "registry/athena/last-hop:1.3.0"};
        for (int i = 0; i < revisions.length; i++) {
            postReport("last-hop-service", null, images[i], revisions[i],
                    report(true, 11, 0, "540" + i, Instant.now().minus(Duration.ofHours(4 - i)).toString()));
        }
        postRollback("last-hop-service", null, "71");
        postRollback("last-hop-service", null, "73");

        String row = rowOf(get("/release/rollback-targets?days=7"), "last-hop-service");
        assertTrue(row.contains("\"maxHops\":3"), "74 撤到 71 是最狠的一次：" + row);
        assertTrue(row.contains("\"lastHops\":1"),
                "最后一次是 74 撤到 73，脚本按这个数说「刚才退了几版」：" + row);
    }

    @Test
    @DisplayName("统计里能看出「那版活了多久」：配不上前一版的回滚只算次数、不算样本")
    void statsCarriesRollbackGaps() {
        postReport("order-service", report(true, 11, 0, "1001", at(2, 9, 0)));
        postRollback("order-service", null, "registry/athena/order:1.3.0");

        String stats = get("/release/stats?application=order-service&days=7");
        assertTrue(stats.contains("\"rollbacks\":1") && stats.contains("\"rollbackSamples\":1"),
                "一版 + 一次回滚，正好一个样本：" + stats);
        double avg = minutes(stats, "avgRollbackAfterMinutes");
        double max = minutes(stats, "maxRollbackAfterMinutes");
        assertTrue(avg > 0, "从 2026-12-14 到现在，活了好几千分钟：" + stats);
        assertEquals(avg, max, 0.001, "只有一个样本时平均与最久相同");

        // point-service 先回滚一版都没发过的服务：次数算它，样本不算它
        postRollback("point-service", null, "registry/athena/point:0.9.0");
        String lonely = get("/release/stats?application=point-service&days=7");
        assertTrue(lonely.contains("\"rollbacks\":1"), lonely);
        assertTrue(lonely.contains("\"rollbackSamples\":0"), lonely);
        assertTrue(lonely.contains("\"avgRollbackAfterMinutes\":null"),
                "没样本是 null 而不是 0——0 会被读成「一发布就被撤」：" + lonely);
    }

    @Test
    @DisplayName("回滚单上能直接读出「撤的是哪一版」：镜像与 revision 就是被撤那次发布的")
    void rollbackDetailCarriesSource() {
        long releaseId = idOf(postReport("order-service", "logs/ticket.md",
                "registry/athena/order:1.4.0", "43", report(true, 11, 0, "1001", at(2, 9, 30))));
        long rollbackId = idOf(postRollback("order-service", "logs/ticket-rollback.md",
                "registry/athena/order:1.3.0", "registry/athena/order:1.3.0", "41"));

        String detail = get("/release/record?id=" + rollbackId);
        assertTrue(detail.contains("\"rolledBackFrom\":{\"id\":" + releaseId), detail);
        assertTrue(detail.contains("\"imageTag\":\"registry/athena/order:1.4.0\""),
                "撤掉的是 1.4.0，不是回滚单自己那个 1.3.0：" + detail);
        assertTrue(detail.contains("\"revision\":\"43\""), detail);
        // rolledBackTo 只在原文里（没有独立列），响应里是转义过的，按转义后的形状断言
        assertTrue(detail.contains("\\\"rolledBackTo\\\":\\\"registry/athena/order:1.3.0\\\""),
                "两个方向都在同一张回滚单上：" + detail);

        assertTrue(get("/release/record?id=" + releaseId).contains("\"rolledBackFrom\":null"),
                "发布记录不会「被撤」");
    }

    @Test
    @DisplayName("中间又发了一版时，回滚单只算在最近那一版头上")
    void rollbackRefBelongsToLatestRelease() {
        long first = idOf(postReport("order-service", report(true, 11, 0, "1001", at(2, 9, 30))));
        long second = idOf(postReport("order-service", report(true, 12, 0, "1002", at(2, 9, 40))));
        long rollbackId = idOf(postRollback("order-service", null, "registry/athena/order:1.2.0"));

        assertTrue(get("/release/record?id=" + first).contains("\"rolledBackBy\":null"),
                "被撤的是后一版，前一版不该认领这张回滚单：" + get("/release/record?id=" + first));
        assertTrue(get("/release/record?id=" + second).contains("\"rolledBackBy\":{\"id\":" + rollbackId),
                "最近那一版才是被撤的：" + get("/release/record?id=" + second));
    }

    @Test
    @DisplayName("回滚记录的参数校验：缺 application / 非法字符 400 且不落库")
    void rejectsBadRollbackInput() {
        assertTrue(postRollback("order service", null, null).contains("\"code\":\"400\""));
        assertTrue(postRollback("order-service", "logs/a\nb.md", null).contains("\"code\":\"400\""));
        assertTrue(postRollback("order-service", null, "r".repeat(129)).contains("\"code\":\"400\""));
        assertEquals(0, count("SELECT COUNT(*) FROM release_record"));
    }

    @Test
    @DisplayName("没有记录返回 404；非法 application 与超长 body 返回 400 且不落库")
    void rejectsBadInput() {
        assertTrue(get("/release/last?application=order-service").contains("\"code\":\"404\""));

        assertTrue(postReport("order service", report(true, 1, 0, "1", at(3, 12, 0)))
                .contains("\"code\":\"400\""));
        String oversized = "{\"ok\":true,\"finishedAt\":\"" + at(3, 12, 0) + "\","
                + "\"assertions\":{\"failed\":0},\"pad\":\"" + "x".repeat(70 * 1024) + "\"}";
        assertTrue(postReport("order-service", oversized).contains("\"code\":\"400\""));
        assertEquals(0, count("SELECT COUNT(*) FROM release_record"));
    }

    @Test
    @DisplayName("/release/stats：次数/失败/回滚/成功率/最后一条，窗口外的记录不算")
    void statsAggregatesWindow() {
        postReport("order-service", report(true, 11, 0, "1001",
                Instant.now().minus(Duration.ofHours(2)).toString()));
        postReport("order-service", report(false, 9, 2, "",
                Instant.now().minus(Duration.ofHours(1)).toString()));
        postRollback("order-service", null, "41");
        postReport("point-service", report(true, 4, 0, "",
                Instant.now().minus(Duration.ofHours(1)).toString()));
        // 窗口外：7 天前那次不该进统计
        postReport("order-service", report(true, 11, 0, "9001",
                Instant.now().minus(Duration.ofDays(9)).toString()));

        String stats = get("/release/stats?days=1");
        assertTrue(stats.contains("\"code\":\"0\""), stats);
        assertTrue(stats.contains("\"application\":\"order-service\""), stats);
        assertTrue(stats.indexOf("order-service") < stats.indexOf("point-service"), "按服务名排序：" + stats);

        String order = stats.substring(stats.indexOf("order-service"));
        assertTrue(order.contains("\"releases\":2"), "1 天内 2 次发布（9 天前那次不算）：" + order);
        assertTrue(order.contains("\"failed\":1"), order);
        assertTrue(order.contains("\"rollbacks\":1"), order);
        assertTrue(order.contains("\"successRate\":0.5"), order);
        assertTrue(order.contains("\"lastKind\":\"rollback\""), "最后一条是回滚单：" + order);

        String only = get("/release/stats?application=point-service&days=1");
        assertEquals(1, occurrences(only, "\"application\":"), only);
        assertTrue(only.contains("\"releases\":1") && only.contains("\"successRate\":1.0"), only);

        String empty = get("/release/stats?application=no-such-service");
        assertTrue(empty.contains("\"data\":[]"), "没有记录是空数组不是 404：" + empty);

        assertTrue(get("/release/stats?application=order service").contains("\"code\":\"400\""));
    }

    @Test
    @DisplayName("/release/operator-stats 的 sinceHours：只算最近几小时；和 days 同时给 400")
    void operatorStatsTakesHoursWindow() {
        postReport("order-service", null, null, null, "zhang.san",
                report(true, 11, 0, "1001", Instant.now().minus(Duration.ofHours(2)).toString()));
        postReport("order-service", null, null, null, "zhang.san",
                report(true, 11, 0, "1002", Instant.now().minus(Duration.ofHours(30)).toString()));
        postReport("point-service", null, null, null, "alice",
                report(true, 4, 0, "", Instant.now().minus(Duration.ofMinutes(30)).toString()));

        String recent = get("/release/operator-stats?application=order-service&sinceHours=6");
        assertTrue(recent.contains("\"code\":\"0\""), recent);
        assertTrue(recent.contains("\"operator\":\"zhang.san\"") && recent.contains("\"releases\":1"),
                "6 小时内只有 2 小时前那条：" + recent);

        String week = get("/release/operator-stats?application=order-service&days=7");
        assertTrue(week.contains("\"releases\":2"), "按天看两条都在：" + week);

        String both = get("/release/operator-stats?days=7&sinceHours=6");
        assertTrue(both.contains("\"code\":\"400\""), "两个窗口同时给要拦下来：" + both);
    }

    @Test
    @DisplayName("/release/operator-stats：按人分组、成功率、没记下人的一档排最后，窗口外不算")
    void operatorStatsGroupsByOperator() {
        postReport("order-service", null, null, null, "zhang.san",
                report(true, 11, 0, "1001", Instant.now().minus(Duration.ofHours(2)).toString()));
        postReport("order-service", null, null, null, "zhang.san",
                report(false, 9, 2, "", Instant.now().minus(Duration.ofHours(1)).toString()));
        postReport("order-service", null, null, null, "ci.bot",
                report(true, 11, 0, "1002", Instant.now().minus(Duration.ofMinutes(30)).toString()));
        // 没记下人的两条：一次发布（红）+ 一次回滚，应聚成同一档
        postReport("order-service", report(false, 9, 2, "", Instant.now().minus(Duration.ofMinutes(20)).toString()));
        postRollback("order-service", null, "41");
        postReport("point-service", null, null, null, "alice",
                report(true, 4, 0, "", Instant.now().minus(Duration.ofHours(1)).toString()));
        // 窗口外：9 天前的发布不该进 1 天窗
        postReport("order-service", null, null, null, "zhang.san",
                report(true, 11, 0, "9001", Instant.now().minus(Duration.ofDays(9)).toString()));

        String stats = get("/release/operator-stats?days=1");
        assertTrue(stats.contains("\"code\":\"0\""), stats);
        assertEquals(4, occurrences(stats, "\"releases\":"), "三个人各一档 + 没记下人的一档：" + stats);
        assertTrue(stats.indexOf("zhang.san") < stats.indexOf("alice"), "发得多的在前（不传 application 取所有服务）：" + stats);
        assertTrue(stats.indexOf("alice") < stats.indexOf("ci.bot"), "同样 1 次按名字排：" + stats);
        assertTrue(stats.indexOf("ci.bot") < stats.indexOf("\"operator\":null"),
                "同样 1 次时，没记下人的一档排最后：" + stats);

        String zhang = stats.substring(stats.indexOf("zhang.san"));
        assertTrue(zhang.contains("\"releases\":2"), "9 天前那次不算：" + zhang);
        assertTrue(zhang.contains("\"failed\":1") && zhang.contains("\"successRate\":0.5"), zhang);

        String unknown = stats.substring(stats.indexOf("\"operator\":null"));
        assertTrue(unknown.contains("\"releases\":1"), unknown);
        assertTrue(unknown.contains("\"failed\":1") && unknown.contains("\"rollbacks\":1"),
                "没记下人的发布与回滚聚在同一档：" + unknown);

        String only = get("/release/operator-stats?application=point-service&days=1");
        assertEquals(1, occurrences(only, "\"operator\":"), only);
        assertTrue(only.contains("\"operator\":\"alice\"") && only.contains("\"successRate\":1.0"), only);

        assertTrue(get("/release/operator-stats?application=order service").contains("\"code\":\"400\""));
    }

    @Test
    @DisplayName("留存视图与清理：预演不动库，confirm=true 只删超期行，每个服务的最新一条钉住不删")
    void retentionAndCleanup() {
        Instant fresh = Instant.now().minus(Duration.ofHours(1));
        Instant old = Instant.now().minus(Duration.ofDays(100));
        postReport("order-service", report(true, 11, 0, "1001", old.toString()));
        postReport("order-service", report(true, 11, 0, "1002", fresh.toString()));
        postReport("point-service", report(true, 4, 0, "", old.toString()));
        postReport("point-service", report(true, 4, 0, "", fresh.toString()));
        // 只有老数据的服务：最新一条同样超期，清理时必须留下它
        postReport("legacy-service", report(true, 3, 0, "", old.toString()));

        String view = get("/release/retention?olderThanDays=90");
        assertTrue(view.contains("\"code\":\"0\""), view);
        assertTrue(view.contains("\"total\":5"), "5 行总量：" + view);
        assertTrue(view.contains("\"older\":3"), "3 行超过 90 天：" + view);
        assertTrue(view.contains("\"wouldDelete\":2"), "legacy 那行被钉住，扣掉后只剩 2 行可删：" + view);
        assertTrue(view.contains("\"pinned\":1"), view);
        assertTrue(view.contains("\"application\":\"legacy-service\"") && view.contains("\"pinned\":true"), view);

        // 分档参考表：legacy-service 最新一条在 100 天前，30/90 两档都要留住它
        assertTrue(Pattern.compile("\"days\":30,\"cutoff\":\"[^\"]+\",\"older\":3,\"wouldDelete\":2,\"pinned\":1")
                .matcher(view).find(), "30 天档该是 3 行超期、钉住 1 行：" + view);
        assertTrue(Pattern.compile("\"days\":90,\"cutoff\":\"[^\"]+\",\"older\":3,\"wouldDelete\":2,\"pinned\":1")
                .matcher(view).find(), "90 天档与主字段口径一致：" + view);

        String scoped = get("/release/retention?application=legacy-service&olderThanDays=90");
        assertTrue(scoped.contains("\"total\":1") && scoped.contains("\"wouldDelete\":0"), scoped);

        String preview = postNoBody("/release/retention/cleanup?olderThanDays=90");
        assertTrue(preview.contains("\"dryRun\":true"), preview);
        assertTrue(preview.contains("\"wouldDelete\":2"), preview);
        assertTrue(preview.contains("\"deleted\":0"), preview);
        // 预演也要说清「会删掉哪段」：cutoff 是闸门，被删的两行都在 100 天前
        assertTrue(preview.contains("\"removed\":{\"oldest\":\""), "预演要给出「将会删掉」的范围：" + preview);
        assertEquals(5, count("SELECT COUNT(*) FROM release_record"), "预演一行都不许动");

        String done = postNoBody("/release/retention/cleanup?olderThanDays=90&confirm=true");
        assertTrue(done.contains("\"dryRun\":false"), done);
        assertTrue(done.contains("\"deleted\":2"), "只有两条超期行可删：" + done);
        // 删掉的那段要能读出来，且必须早于闸门：库里最老的也就 100 天前
        Matcher removedAt = Pattern.compile("\"removed\":\\{\"oldest\":\"([^\"]+)\",\"newest\":\"([^\"]+)\"\\}")
                .matcher(done);
        assertTrue(removedAt.find(), "清理结果要带「删掉的那段」：" + done);
        Instant removedOldest = Instant.parse(removedAt.group(1));
        Instant removedNewest = Instant.parse(removedAt.group(2));
        assertTrue(removedOldest.isBefore(Instant.now().minus(Duration.ofDays(90))),
                "删掉的区间必须早于闸门：" + removedAt.group(1));
        assertTrue(removedNewest.isBefore(removedOldest.plus(Duration.ofDays(1))),
                "两行几乎同时写入，区间不该跨天：" + removedAt.group(2));
        assertEquals(3, count("SELECT COUNT(*) FROM release_record"));
        assertEquals(1, count("SELECT COUNT(*) FROM release_record WHERE application = 'legacy-service'"),
                "只有老数据的服务也要留最后一条");
        // 留下的那一条正是被钉住的旧行：全库只剩 1 行超期数据，且属于 legacy-service
        assertEquals(1, count("SELECT COUNT(*) FROM release_record WHERE finished_at < NOW() - INTERVAL 90 DAY"),
                "超期行只该剩被钉住的那一条");
        assertEquals(1, count("SELECT COUNT(*) FROM release_record WHERE application = 'legacy-service' "
                + "AND finished_at < NOW() - INTERVAL 90 DAY"), "被钉住的必须是它自己那条旧行");
        assertEquals(2, count("SELECT COUNT(*) FROM release_record WHERE finished_at >= NOW() - INTERVAL 90 DAY"),
                "两个服务的近期记录都还在");

        // 再跑一次：没有可删的了，deleted=0 而不是报错，区间也退化成空
        String again = postNoBody("/release/retention/cleanup?olderThanDays=90&confirm=true");
        assertTrue(again.contains("\"deleted\":0"), again);
        assertTrue(again.contains("\"removed\":{\"oldest\":null,\"newest\":null}"),
                "没东西可删时区间两端是 null，不是拿上次的数：" + again);

        assertTrue(get("/release/retention?olderThanDays=7").contains("\"code\":\"400\""), "低于 30 天必须拒绝");
        assertTrue(postNoBody("/release/retention/cleanup?olderThanDays=7").contains("\"code\":\"400\""));
        assertTrue(get("/release/retention?application=order service").contains("\"code\":\"400\""));
    }

    @Test
    @DisplayName("留存视图的按窗口分档：30/90/180/365 各剩多少超期行、真清会少多少")
    void retentionTiersByWindow() {
        postReport("order-service", report(true, 11, 0, "2001",
                Instant.now().minus(Duration.ofDays(400)).toString()));
        postReport("order-service", report(true, 11, 0, "2002",
                Instant.now().minus(Duration.ofDays(200)).toString()));
        postReport("order-service", report(true, 11, 0, "2003",
                Instant.now().minus(Duration.ofDays(40)).toString()));
        postReport("order-service", report(true, 11, 0, "2004",
                Instant.now().minus(Duration.ofHours(1)).toString()));

        String view = get("/release/retention?olderThanDays=90");
        // 最新一条 1 小时前 → 任何档都不钉住；400/200/40 三天前 + 1 小时前 → 四档依次 3/2/2/1
        assertTier(view, 30, 3, 3, 0);
        assertTier(view, 90, 2, 2, 0);
        assertTier(view, 180, 2, 2, 0);
        assertTier(view, 365, 1, 1, 0);
        // 四档是「调参参考表」，不跟请求窗口走：传 45 天，四档仍是 30/90/180/365
        String other = get("/release/retention?olderThanDays=45");
        assertTier(other, 30, 3, 3, 0);
        assertTier(other, 365, 1, 1, 0);
    }

    private void assertTier(String view, int days, int older, int wouldDelete, int pinned) {
        String pattern = "\"days\":" + days + ",\"cutoff\":\"[^\"]+\",\"older\":" + older
                + ",\"wouldDelete\":" + wouldDelete + ",\"pinned\":" + pinned;
        assertTrue(Pattern.compile(pattern).matcher(view).find(),
                days + " 天档该是 older=" + older + ",wouldDelete=" + wouldDelete + ",pinned=" + pinned + "：" + view);
    }

    private String postNoBody(String path) {
        return RestClient.create()
                .post().uri("http://127.0.0.1:" + port + path)
                .retrieve()
                .body(String.class);
    }

    private String postReport(String application, String json) {
        return postReport(application, null, json);
    }


    private String postReportInBatch(String application, String environment, String batchNo, String image,
                                     String revision, String json) {
        UriComponentsBuilder builder = UriComponentsBuilder
                .fromUriString("http://127.0.0.1:" + port + "/release/report")
                .queryParam("application", application)
                .queryParam("batchNo", batchNo);
        if (image != null) {
            builder.queryParam("image", image);
        }
        if (revision != null) {
            builder.queryParam("revision", revision);
        }
        if (environment != null) {
            builder.queryParam("environment", environment);
        }
        return RestClient.create()
                .post().uri(builder.encode().build().toUri())
                .contentType(MediaType.APPLICATION_JSON)
                .body(json)
                .retrieve()
                .body(String.class);
    }

    private String getBatch(String batchNo, String applications, String environment) {
        UriComponentsBuilder builder = UriComponentsBuilder
                .fromUriString("http://127.0.0.1:" + port + "/release/batch")
                .queryParam("batchNo", batchNo);
        if (applications != null) {
            builder.queryParam("applications", applications);
        }
        if (environment != null) {
            builder.queryParam("environment", environment);
        }
        return RestClient.create()
                .get().uri(builder.encode().build().toUri())
                .retrieve()
                .body(String.class);
    }

    private String postReport(String application, String ticketPath, String json) {
        return postReport(application, ticketPath, null, null, json);
    }

    private String postReport(String application, String ticketPath, String image, String revision, String json) {
        return postReport(application, ticketPath, image, revision, null, json);
    }

    private String postReport(String application, String ticketPath, String image, String revision, String operator,
                              String json) {
        return postReport(application, ticketPath, image, revision, operator, null, null, json);
    }

    private String postReport(String application, String ticketPath, String image, String revision, String operator,
                              String environment, String trigger, String json) {
        // 用 URI 对象而不是字符串：RestClient 对字符串会再编码一次，%2F 会变成 %252F
        UriComponentsBuilder builder = UriComponentsBuilder
                .fromUriString("http://127.0.0.1:" + port + "/release/report")
                .queryParam("application", application);
        if (ticketPath != null) {
            builder.queryParam("ticketPath", ticketPath);
        }
        if (image != null) {
            builder.queryParam("image", image);
        }
        if (revision != null) {
            builder.queryParam("revision", revision);
        }
        if (operator != null) {
            builder.queryParam("operator", operator);
        }
        if (environment != null) {
            builder.queryParam("environment", environment);
        }
        if (trigger != null) {
            builder.queryParam("trigger", trigger);
        }
        return RestClient.create()
                .post().uri(builder.encode().build().toUri())
                .contentType(MediaType.APPLICATION_JSON)
                .body(json)
                .retrieve()
                .body(String.class);
    }

    private static double minutes(String json, String field) {
        Matcher matcher = Pattern.compile("\"" + field + "\":(?<v>[0-9.]+)").matcher(json);
        assertTrue(matcher.find(), "统计里要有 " + field + "：" + json);
        return Double.parseDouble(matcher.group("v"));
    }

    private static long idOf(String response) {
        Matcher matcher = Pattern.compile("\"id\":(?<id>\\d+)").matcher(response);
        assertTrue(matcher.find(), "回执要带自增主键：" + response);
        return Long.parseLong(matcher.group("id"));
    }

    private static int occurrences(String text, String needle) {
        int count = 0;
        int from = 0;
        while ((from = text.indexOf(needle, from)) >= 0) {
            count++;
            from += needle.length();
        }
        return count;
    }

    private String postRollback(String application, String ticketPath, String rolledBackTo) {
        return postRollback(application, ticketPath, rolledBackTo, null, null);
    }

    private String postRollback(String application, String ticketPath, String rolledBackTo, String image,
                                String revision) {
        return postRollback(application, ticketPath, rolledBackTo, image, revision, null);
    }

    private String postRollback(String application, String ticketPath, String rolledBackTo, String image,
                                String revision, String operator) {
        return postRollback(application, ticketPath, rolledBackTo, image, revision, operator, null, null);
    }

    private String postRollback(String application, String ticketPath, String rolledBackTo, String image,
                                String revision, String operator, String environment, String trigger) {
        UriComponentsBuilder builder = UriComponentsBuilder
                .fromUriString("http://127.0.0.1:" + port + "/release/rollback")
                .queryParam("application", application);
        if (ticketPath != null) {
            builder.queryParam("ticketPath", ticketPath);
        }
        if (rolledBackTo != null) {
            builder.queryParam("rolledBackTo", rolledBackTo);
        }
        if (image != null) {
            builder.queryParam("image", image);
        }
        if (revision != null) {
            builder.queryParam("revision", revision);
        }
        if (operator != null) {
            builder.queryParam("operator", operator);
        }
        if (environment != null) {
            builder.queryParam("environment", environment);
        }
        if (trigger != null) {
            builder.queryParam("trigger", trigger);
        }
        return RestClient.create()
                .post().uri(builder.encode().build().toUri())
                .retrieve()
                .body(String.class);
    }

    private String getWithImage(String path, String image) {
        UriComponentsBuilder builder = UriComponentsBuilder
                .fromUriString("http://127.0.0.1:" + port + path)
                .queryParam("image", image);
        return RestClient.create()
                .get().uri(builder.encode().build().toUri())
                .retrieve()
                .body(String.class);
    }

    private String getWithEnvTrigger(String path, String environment, String trigger) {
        UriComponentsBuilder builder = UriComponentsBuilder
                .fromUriString("http://127.0.0.1:" + port + path);
        if (environment != null) {
            builder.queryParam("environment", environment);
        }
        if (trigger != null) {
            builder.queryParam("trigger", trigger);
        }
        return RestClient.create()
                .get().uri(builder.encode().build().toUri())
                .retrieve()
                .body(String.class);
    }

    private String getLast(String application) {
        return get("/release/last?application=" + application);
    }

    /** 从数组 JSON 里切出某个服务那一行：断字段不用整套反序列化。 */
    private static String rowOf(String json, String application) {
        int start = json.indexOf("{\"application\":\"" + application + "\"");
        assertTrue(start >= 0, "没有 " + application + " 这一行：" + json);
        int end = json.indexOf("{\"application\"", start + 1);
        return end < 0 ? json.substring(start) : json.substring(start, end);
    }

    private String get(String path) {
        return RestClient.create()
                .get().uri("http://127.0.0.1:" + port + path)
                .retrieve()
                .body(String.class);
    }

    private int count(String sql) {
        Integer value = jdbcTemplate.queryForObject(sql, Integer.class);
        return value == null ? 0 : value;
    }

    private static String report(boolean ok, int passed, int failed, String orderId, String finishedAt) {
        return report(ok, passed, failed, orderId, "smoke-1", finishedAt);
    }

    /**
     * 相对现在造时间：{@code daysAgo} 天前的 HH:mm（UTC）。
     * <p>
     * 不写死日期：{@code /release/versions}、{@code /release/stats} 默认按 7 天窗口过滤，
     * 写死的「某天 12:00」会随日子推移滑出窗口——2026-12-20 那天 12-13 12:00 的数据就整批查不到了，
     * 两条测试一起红，看着像功能坏了，其实只是日期过期。
     */
    private static String at(int daysAgo, int hour, int minute) {
        return Instant.now().atZone(ZoneOffset.UTC).minusDays(daysAgo)
                .withHour(hour).withMinute(minute).withSecond(0).withNano(0)
                .format(DateTimeFormatter.ISO_INSTANT);
    }

    private static String report(boolean ok, int passed, int failed, String orderId, String requestNo,
                                 String finishedAt) {
        return """
                {"startedAt":"%s","finishedAt":"%s","requestNo":"%s","orderId":"%s",
                 "assertions":{"passed":%d,"failed":%d},"ok":%s,
                 "targets":{"order":"http://127.0.0.1:8011"},"results":[]}"""
                .formatted(at(3, 11, 59), finishedAt, requestNo, orderId, passed, failed, ok);
    }

    // ---- 按镜像查记录的索引 ----

    @Test
    @DisplayName("按镜像查记录：索引在，列顺序是 image_tag, kind")
    void imageIndexExists() {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT COLUMN_NAME FROM information_schema.STATISTICS"
                        + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'release_record'"
                        + " AND INDEX_NAME = 'idx_release_image' ORDER BY SEQ_IN_INDEX");
        List<String> columns = rows.stream().map(row -> String.valueOf(row.get("COLUMN_NAME"))).toList();
        assertEquals(List.of("image_tag", "kind"), columns,
                "idx_release_image 必须是 (image_tag, kind)：顺序反了「只给镜像」那条就用不上");
    }

    /**
     * 横跳史（{@code ?kind=rollback&image=…}，故意不带 application）与「只给镜像」两条读口都要走索引。
     * <p>
     * 先造够数据：只有几行时 MySQL 会判全表扫更便宜（{@code type=ALL, key=NULL}），
     * 那种断言是给自己找假红。比例按真实情况来——回滚远少于发布。
     */
    @Test
    @DisplayName("按镜像查记录走索引：横跳史与 ?image= 都不是全表扫")
    void imageLookupUsesIndex() {
        seedImages(2_000, 100);

        Map<String, Object> rollback = jdbcTemplate.queryForMap(
                "EXPLAIN SELECT id, finished_at FROM release_record WHERE kind = ? AND image_tag = ?"
                        + " ORDER BY finished_at DESC, id DESC LIMIT 5", "rollback", ROLLBACK_IMAGE);
        assertEquals("idx_release_image", rollback.get("key"), "横跳史应走 idx_release_image：" + rollback);
        assertEquals("ref", rollback.get("type"), "横跳史应是等值查找而不是全表扫：" + rollback);

        Map<String, Object> byImage = jdbcTemplate.queryForMap(
                "EXPLAIN SELECT id, finished_at FROM release_record WHERE image_tag = ?"
                        + " ORDER BY finished_at DESC, id DESC LIMIT 2", RELEASE_IMAGE_PREFIX + "42");
        assertEquals("idx_release_image", byImage.get("key"), "?image= 应走 idx_release_image：" + byImage);
        assertEquals("ref", byImage.get("type"), "?image= 应是等值查找而不是全表扫：" + byImage);
    }

    /**
     * 启动期索引体检在真库上的三种结论。
     * <p>
     * {@code DROP INDEX} 之后**必须补回来**：{@code @BeforeEach} 只 {@code DELETE} 行、不重建表，
     * 一条用例把索引 drop 掉，后面四十几条都会受影响——而且是「变慢」这种看不出来的影响。
     */
    @Test
    @DisplayName("启动时的索引体检：真库在位 OK，drop 之后 MISSING，补回来又 OK")
    void schemaCheckSeesRealIndex() {
        assertEquals(ReleaseSchemaCheck.State.OK, new ReleaseSchemaCheck(jdbcTemplate).state(),
                "按 docs/sql/alert.sql 建出来的表应该带着 idx_release_image");

        jdbcTemplate.execute("DROP INDEX idx_release_image ON release_record");
        try {
            ReleaseSchemaCheck missing = new ReleaseSchemaCheck(jdbcTemplate);
            assertEquals(ReleaseSchemaCheck.State.MISSING, missing.state(), "drop 之后必须报缺");
            assertTrue(missing.columns().isEmpty(), "drop 之后读不到列：" + missing.columns());
        } finally {
            jdbcTemplate.execute("ALTER TABLE release_record ADD KEY idx_release_image (image_tag, kind)");
        }

        assertEquals(ReleaseSchemaCheck.State.OK, new ReleaseSchemaCheck(jdbcTemplate).state(),
                "补回索引后应当回到 OK");
    }

    @Test
    @DisplayName("GET /release/schema：现查，drop 索引后同一个地址立刻变 MISSING 并给 ALTER")
    void schemaEndpointSeesChangeWithoutRestart() {
        assertTrue(get("/release/schema").contains("\"state\":\"OK\""),
                "建表脚本带索引，端点应当报 OK：" + get("/release/schema"));

        jdbcTemplate.execute("DROP INDEX idx_release_image ON release_record");
        try {
            String missing = get("/release/schema");
            assertTrue(missing.contains("\"state\":\"MISSING\""), "drop 之后必须报 MISSING：" + missing);
            assertTrue(missing.contains("ALTER TABLE release_record ADD KEY idx_release_image (image_tag, kind);"),
                    "缺了就要给能直接粘的 ALTER：" + missing);
        } finally {
            jdbcTemplate.execute("ALTER TABLE release_record ADD KEY idx_release_image (image_tag, kind)");
        }

        assertTrue(get("/release/schema").contains("\"state\":\"OK\""),
                "补回索引后不重启也应当回到 OK：" + get("/release/schema"));
    }

    private static final String RELEASE_IMAGE_PREFIX = "registry/athena/order:release-";

    private static final String ROLLBACK_IMAGE = "registry/athena/order:rollback-7";

    /**
     * 造一批发布与回滚记录，每个镜像各不相同（按镜像查只该命中一行，索引才有吸引力）。
     * <p>
     * 规模刻意压到两千行：MySQL 认的是「等值命中一行」这件事，不是「表很大」——三千行时它已经会选索引。
     * 第一版造了两万行，一次 batchUpdate 把容器顶死（本机 Docker 只有 16 GB、常驻二十多个容器），
     * 后面十五条用例连带报 {@code CannotGetJdbcConnection}，看着像功能坏了。
     * 分块提交也是为同一个理由：一次两万行的多值 INSERT 会把容器内存打成峰值。
     */
    private void seedImages(int releases, int rollbacks) {
        String sql = "INSERT INTO release_record"
                + " (application, kind, finished_at, smoke_ok, passed, failed, image_tag, revision, environment)"
                + " VALUES (?, ?, ?, ?, 3, 0, ?, ?, 'athena-prod')";
        List<Object[]> args = new ArrayList<>(releases + rollbacks);
        long now = System.currentTimeMillis();
        for (int i = 0; i < releases; i++) {
            args.add(new Object[]{"order-service", "release", new Timestamp(now - i * 60_000L), 1,
                    RELEASE_IMAGE_PREFIX + i, String.valueOf(1000 + i)});
        }
        for (int i = 0; i < rollbacks; i++) {
            args.add(new Object[]{"order-service", "rollback", new Timestamp(now - i * 7 * 60_000L), 0,
                    "registry/athena/order:rollback-" + i, String.valueOf(900 + i)});
        }
        int chunk = 200;
        for (int from = 0; from < args.size(); from += chunk) {
            jdbcTemplate.batchUpdate(sql, args.subList(from, Math.min(from + chunk, args.size())));
        }
    }

    // ---- schema ----

    private static void initSchema() {
        String script = readSchemaScript("alert.sql");
        try (Connection connection = DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(),
                MYSQL.getPassword());
             Statement statement = connection.createStatement()) {
            for (String rawSql : script.split(";")) {
                String sql = stripComments(rawSql);
                if (!sql.isEmpty()) {
                    statement.execute(sql);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("初始化发布记录表失败", e);
        }
    }

    private static String stripComments(String sql) {
        return Arrays.stream(sql.split("\n"))
                .filter(line -> !line.trim().startsWith("--"))
                .collect(Collectors.joining("\n"))
                .trim();
    }

    private static String readSchemaScript(String fileName) {
        Path[] candidates = {Path.of("docs/sql/" + fileName),
                Path.of("../../docs/sql/" + fileName),
                Path.of("../../../docs/sql/" + fileName)};
        for (Path candidate : candidates) {
            if (Files.exists(candidate)) {
                try {
                    return Files.readString(candidate);
                } catch (IOException e) {
                    throw new IllegalStateException("读取 " + candidate + " 失败", e);
                }
            }
        }
        throw new IllegalStateException("未找到 docs/sql/" + fileName + "，集成测试无法初始化表结构");
    }

    // ---- 批次 ----

    @Test
    @DisplayName("按批看：给了清单就点名漏发的那个，每个服务取最近一条，老记录不带批次不掺进来")
    void batchReportsMissingApplication() {
        String batch = "CHG-IT-" + System.nanoTime();
        postReportInBatch("order-service", "athena-prod", batch, "registry/athena/order:1.4.0", "41", report(true, 11, 0, "1001", at(0, 10, 0)));
        postReportInBatch("order-service", "athena-prod", batch, "registry/athena/order:1.4.0", "42", report(true, 11, 0, "1002", at(0, 10, 5)));
        postReportInBatch("stock-service", "athena-prod", batch, "registry/athena/stock:1.4.0", "7", report(true, 9, 0, "1003", at(0, 10, 9)));
        // 同一批里又发了别的集群/别的批：都不该混进来
        postReportInBatch("point-service", "athena-staging", batch, "registry/athena/point:1.4.0", "3", report(true, 7, 0, "1004", at(0, 10, 11)));
        postReportInBatch("point-service", "athena-prod", batch + "-other", "registry/athena/point:1.4.0", "3", report(true, 7, 0, "1005", at(0, 10, 12)));

        String json = getBatch(batch, "order-service,stock-service,point-service", "athena-prod");
        assertTrue(json.contains("\"expected\":3"), json);
        assertTrue(json.contains("\"reported\":2"), json);
        assertTrue(json.contains("\"missing\":[\"point-service\"]"), json);
        assertTrue(json.contains("\"state\":\"missing\""), json);
        assertTrue(json.contains("\"revision\":\"42\""), "同一批发两次取最近那条：" + json);
        assertFalse(json.contains("\"revision\":\"41\""), json);
        // attempts：order 发了两次、stock 一次、point 一次没发（0）——「改完重发」与「一次就成」要分得开
        assertTrue(json.contains("\"application\":\"order-service\",\"state\":\"ok\",\"attempts\":2"), json);
        assertTrue(json.contains("\"application\":\"stock-service\",\"state\":\"ok\",\"attempts\":1"), json);
        assertTrue(json.contains("\"application\":\"point-service\",\"state\":\"missing\",\"attempts\":0"), json);

        // 不给清单：只报这批上报过谁，expected/missing 留空
        String loose = getBatch(batch, null, "athena-prod");
        assertTrue(loose.contains("\"expected\":null"), loose);
        assertTrue(loose.contains("\"missing\":null"), loose);
        assertTrue(loose.contains("\"reported\":2"), loose);

        assertEquals(2, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM release_record WHERE batch_no = ? AND application = 'order-service'",
                Integer.class, batch), "同一批发两次，两条记录都留着（重发的历史不覆盖）");
    }

    @Test
    @DisplayName("按批看：缺 batchNo 是 400，不查库")
    void batchRequiresBatchNo() {
        String json = get("/release/batch?applications=order-service");
        assertTrue(json.contains("\"code\":\"400\""), json);
        assertTrue(json.contains("batchNo 不能为空"), json);
    }

    @Test
    @DisplayName("批次索引在：(batch_no, application)")
    void batchIndexExists() {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT COLUMN_NAME FROM information_schema.STATISTICS"
                        + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'release_record'"
                        + " AND INDEX_NAME = 'idx_release_batch' ORDER BY SEQ_IN_INDEX");
        List<String> columns = rows.stream().map(row -> String.valueOf(row.get("COLUMN_NAME"))).toList();
        assertEquals(List.of("batch_no", "application"), columns,
                "按批查是 batch_no 打头圈范围、application 分服务");
    }
}
