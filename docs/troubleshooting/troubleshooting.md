> 说明：本文记录的是历史排查过程。工程已移除 `bootstrap.yml`（`spring-cloud-starter-bootstrap` 不再是依赖），
> 相关章节只用于理解当时的报错，不要再照做。

# Problem

## Param 'serviceName' is illegal, serviceName is blank

add

```
		<dependency>
			<groupId>org.springframework.cloud</groupId>
			<artifactId>spring-cloud-starter-bootstrap</artifactId>
		</dependency>
```


