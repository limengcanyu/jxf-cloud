package com.spring.cloud.common.elasticsearch;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.context.annotation.Import;
import org.springframework.data.elasticsearch.client.elc.ElasticsearchTemplate;

@AutoConfiguration
@ConditionalOnClass(ElasticsearchTemplate.class)
@Import(ElasticsearchService.class)
public class ElasticsearchAutoConfiguration {
}
