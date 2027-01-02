package com.spring.cloud.user.service;

import com.alibaba.fastjson2.JSONObject;
import com.spring.cloud.common.util.JwtRsaUtil;
import io.jsonwebtoken.Claims;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 登录链路集成测试：真实 MySQL 容器 + 完整 Spring 上下文，覆盖「查账号 → 校验口令 → 签发 token」。
 * <p>
 * 建表脚本直接复用仓库中的 docs/sql/user.sql，避免测试与线上脚本两份 DDL 漂移。
 * 运行需要本机或 CI 提供 Docker。
 */
@ActiveProfiles("common")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "eureka.client.enabled=false",
        "spring.cloud.discovery.enabled=false",
        "spring.cloud.service-registry.auto-registration.enabled=false",
        "logging.file.name=target/logs/user-service-test.log"
})
class LoginIntegrationTest {

    private static final String SEED_USERNAME = "admin";

    private static final String SEED_PASSWORD = "123456";

    private static final String SEED_TENANT_ID = "T000001";

    private static final String JSON_CONTENT_TYPE = "application/json";

    private static final MySQLContainer MYSQL = new MySQLContainer(DockerImageName.parse("mysql:8.4"))
            .withLabel("io.jxf.project", "jxf-cloud")
            .withDatabaseName("seata_user")
            .withUsername("test")
            .withPassword("test")
            .withUrlParam("connectTimeout", "5000")
            .withUrlParam("socketTimeout", "60000");

    private static final HttpClient HTTP_CLIENT = HttpClient.newHttpClient();

    static {
        MYSQL.start();
        initSchema();
        initJwtKeys();
    }

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void datasourceProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
    }

    @AfterAll
    static void tearDown() {
        System.clearProperty("jwt.private-key");
        System.clearProperty("jwt.public-key");
        MYSQL.stop();
    }

    @Test
    @DisplayName("admin 登录成功，签发的 token 可解析出账号归属")
    void loginSuccess() {
        HttpResponse<String> response = login(SEED_USERNAME, SEED_PASSWORD, SEED_TENANT_ID);

        assertEquals(200, response.statusCode());
        JSONObject body = JSONObject.parseObject(response.body());
        assertEquals("0", body.getString("code"));

        JSONObject data = body.getJSONObject("data");
        assertNotNull(data);
        assertEquals("T000001", data.getString("tenantId"));
        assertEquals("C000001", data.getString("companyId"));
        assertEquals("U000001", data.getString("userId"));

        String token = data.getString("token");
        assertNotNull(token);

        Claims claims = JwtRsaUtil.parseToken(token);
        assertNotNull(claims);
        assertEquals("T000001", claims.get("tenantId"));
        assertEquals("C000001", claims.get("companyId"));
        assertEquals("U000001", claims.get("userId"));
    }

    @Test
    @DisplayName("口令错误返回 401，且不返回 token")
    void loginWithWrongPassword() {
        HttpResponse<String> response = login(SEED_USERNAME, "wrong-password", SEED_TENANT_ID);

        assertEquals(401, response.statusCode());
        JSONObject body = JSONObject.parseObject(response.body());
        assertEquals("401", body.getString("code"));
        assertNull(body.getJSONObject("data"));
    }

    @Test
    @DisplayName("租户不匹配返回 401")
    void loginWithWrongTenant() {
        HttpResponse<String> response = login(SEED_USERNAME, SEED_PASSWORD, "T999999");

        assertEquals(401, response.statusCode());
        JSONObject body = JSONObject.parseObject(response.body());
        assertEquals("401", body.getString("code"));
    }

    @Test
    @DisplayName("被篡改的 token 无法通过校验")
    void tamperedTokenIsRejected() {
        String token = issueToken();
        String tampered = token.substring(0, token.length() - 4) + "AAAA";

        assertNull(JwtRsaUtil.parseToken(tampered));
    }

    private String issueToken() {
        JSONObject body = JSONObject.parseObject(login(SEED_USERNAME, SEED_PASSWORD, SEED_TENANT_ID).body());
        JSONObject data = body.getJSONObject("data");
        assertNotNull(data);
        return data.getString("token");
    }

    private HttpResponse<String> login(String username, String password, String tenantId) {
        String requestBody = new JSONObject()
                .fluentPut("username", username)
                .fluentPut("password", password)
                .fluentPut("tenantId", tenantId)
                .toJSONString();
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/user/login"))
                .header("Content-Type", JSON_CONTENT_TYPE)
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();
        try {
            return HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new IllegalStateException("调用登录接口失败", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("调用登录接口被中断", e);
        }
    }

    /**
     * 执行 docs/sql/user.sql 中的建表与初始化数据，跳过其中的建库语句（库由容器创建）。
     */
    private static void initSchema() {
        String script = readSchemaScript();
        try (Connection connection = DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(),
                MYSQL.getPassword());
             Statement statement = connection.createStatement()) {
            for (String rawSql : script.split(";")) {
                String sql = stripComments(rawSql);
                String upperCase = sql.toUpperCase(Locale.ROOT);
                if (sql.isEmpty() || upperCase.startsWith("CREATE DATABASE") || upperCase.startsWith("USE ")) {
                    continue;
                }
                statement.execute(sql);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("初始化 sys_user 表失败", e);
        }
    }

    private static String stripComments(String sql) {
        return Arrays.stream(sql.split("\n"))
                .filter(line -> !line.trim().startsWith("--"))
                .collect(Collectors.joining("\n"))
                .trim();
    }

    private static String readSchemaScript() {
        Path[] candidates = {Path.of("docs/sql/user.sql"), Path.of("../docs/sql/user.sql"),
                Path.of("../../docs/sql/user.sql")};
        for (Path candidate : candidates) {
            if (Files.exists(candidate)) {
                try {
                    return Files.readString(candidate);
                } catch (IOException e) {
                    throw new IllegalStateException("读取 " + candidate + " 失败", e);
                }
            }
        }
        throw new IllegalStateException("未找到 docs/sql/user.sql，集成测试无法初始化数据");
    }

    /**
     * 生成一次性 RSA 密钥对写入系统属性，供 JwtRsaUtil 签发与校验使用。
     */
    private static void initJwtKeys() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            KeyPair keyPair = generator.generateKeyPair();
            System.setProperty("jwt.private-key",
                    Base64.getEncoder().encodeToString(keyPair.getPrivate().getEncoded()));
            System.setProperty("jwt.public-key",
                    Base64.getEncoder().encodeToString(keyPair.getPublic().getEncoded()));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("生成测试用 JWT 密钥失败", e);
        }
    }
}
