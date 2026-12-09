# rock-cloud

## 版本基线

| 组件 | 版本 |
| --- | --- |
| JDK | 25 |
| Spring Boot | 4.0.10 |
| Spring Cloud | 2025.1.5 |
| Spring Cloud Alibaba | 2025.1.0.0 |
| MyBatis-Plus | 3.5.19 |
| Springdoc OpenAPI | 3.0.3 |

依赖版本统一在 `athena-bom` 中管理，业务模块不要重复声明版本号。

## 运行前置条件

- 数据库连接通过环境变量注入：`DB_HOST`、`DB_PORT`、`DB_USERNAME`、`DB_PASSWORD`。
- JWT 密钥通过环境变量注入：`JWT_PRIVATE_KEY`、`JWT_PUBLIC_KEY`（或同名系统属性），缺失时签发/校验会直接报错。
- Seata 依赖 Nacos（默认 `127.0.0.1:8848`），未启动时事务相关服务无法完整运行。
- 用户数据表初始化脚本：`docs/sql/user.sql`（初始账号 `admin / 123456`，上线前务必修改）。
- 测试规范见 `TESTING.md`。

## 登录与鉴权

登录接口 `POST /user/login`（经网关访问），请求体：

```json
{"username": "admin", "password": "123456", "tenantId": "T000001"}
```

返回 `data.token`，后续请求把 token 放入请求头 `token`（不加 Bearer 前缀）。网关 `AuthGlobalFilter` 校验签名后，用 token 中的 `tenantId/companyId/userId` 覆盖同名请求头，并写入 `verifySignature=succed`；校验失败返回 401 与 `{"code":"401","message":"..."}`。

免鉴权路径通过 `gateway.auth.whitelist` 配置，默认包含 `/user/login`、`/actuator/**`、`/v3/api-docs/**`、`/*/v3/api-docs/**`、`/doc.html`、`/webjars/**`。

生成 RSA 密钥（Base64 后写入环境变量，注意去掉换行）：

```bash
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out jwt_private.pem
openssl pkcs8 -topk8 -nocrypt -in jwt_private.pem -outform DER | base64 | tr -d '\n'   # JWT_PRIVATE_KEY
openssl rsa -in jwt_private.pem -pubout -outform DER | base64 | tr -d '\n'             # JWT_PUBLIC_KEY
```

## spring-cloud-eureka-server

http://localhost:8761


## spring-cloud-admin-server

http://localhost:8762

## log

日志默认配置在 spring-boot.jar 中


## Spring Boot Admin

### Logfile Viewer

application.properties
logging.file.name=/var/log/sample-boot-application.log
logging.pattern.file=%clr(%d{yyyy-MM-dd HH:mm:ss.SSS}){faint} %clr(%5p) %clr(${PID}){magenta} %clr(---){faint} %clr([%15.15t]){faint} %clr(%-40.40logger{39}){cyan} %clr(:){faint} %m%n%wEx 


## api-docs 聚合（springdoc）

原 knife4j 模块已迁移到 Springdoc OpenAPI（knife4j 无 Spring Boot 4 版本）。

http://localhost:8061/doc.html

## maven package skip test

cmd中执行

mvn clean package -Dmaven.test.skip=true

mvn -Prelease-nacos clean install -U -Dmaven.test.skip=true

## Prometheus

micro-service1 访问 prometheus endpoint

http://localhost:8081/actuator/prometheus

## kubernetes

$(statefulset name)-$(ordinal)

$(service name).$(namespace).svc.cluster.local

namespace: default

statefulset name: eureka-server

headless service name: eureka-server-headless

service name: eureka-server

eureka-server-0.eureka-server-headless.default.svc.cluster.local

eureka-server-1.eureka-server-headless.default.svc.cluster.local

eureka-server-2.eureka-server-headless.default.svc.cluster.local


KubeSphere 创建工作负载时指定环境变量

JAVA_OPTS

-spring.profiles.active=k8s


node ip:

192.168.66.131

eureka server:

http://192.168.66.131:32372/

http://192.168.66.131:32372/hello


micro-service1:

http://192.168.66.131:31561/getName

gateway:

http://192.168.66.131:30456/service1/getName

## Memory Analyzer (MAT)

解决高版本低JDK无法启动问题

cmd窗口执行:

set PATH=E:\Java\jdk-17.0.1\bin

.\MemoryAnalyzer.exe

### Feign拦截器

1. 编写拦截器

com.spring.cloud.common.interceptor.FeignRequestInterceptor

2. 在user-service中配置Feign调用拦截器

```yaml
feign:
  client:
    config:
      default: # 对所有服务的feign调用有效
        requestInterceptors:
          - com.spring.cloud.common.interceptor.FeignRequestInterceptor
#      spring-cloud-order-service: # 针对特定服务的feign调用有效
#        requestInterceptors:
#          - com.spring.cloud.common.interceptor.FeignRequestInterceptor

```

在user-service中通过feign调用order-server时，发起的请求都会被该拦截器拦截

3. 在order-service中配置请求拦截器

com.spring.cloud.common.interceptor.FeignAuthInterceptor

该拦截器通过WebMvcConfig配置，相当于web请求拦截器

其它服务对order-service服务发起的调用，包括通过feign发起的，请求都会被该拦截器拦截

