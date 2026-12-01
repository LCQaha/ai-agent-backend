package com.lcq.aiagent.kb;

import javax.sql.DataSource;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "app.kb.enabled", havingValue = "true")
class UploadSchemaConfiguration {
    @Bean
    InitializingBean uploadSchema(DataSource dataSource, JdbcTemplate jdbc, TransactionTemplate transactions) {
        return () -> transactions.executeWithoutResult(status -> {
            jdbc.execute("SELECT pg_advisory_xact_lock(610244, 1)");
            new ResourceDatabasePopulator(new ClassPathResource("db/kb-auth.sql"),
                    new ClassPathResource("db/kb-upload.sql")).execute(dataSource);
            if (Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT to_regclass('public.kb_document') IS NULL", Boolean.class))) {
                new ResourceDatabasePopulator(new ClassPathResource("db/kb-documents.sql")).execute(dataSource);
            }
            new ResourceDatabasePopulator(new ClassPathResource("db/kb-file-deletions.sql")).execute(dataSource);
        });
    }

    @Bean
    @DependsOn("uploadSchema")
    @ConditionalOnProperty(name = "app.kb.etl.enabled", havingValue = "true")
    InitializingBean etlSchema(DataSource dataSource, JdbcTemplate jdbc, TransactionTemplate transactions) {
        return () -> transactions.executeWithoutResult(status -> {
            jdbc.execute("SELECT pg_advisory_xact_lock(610244, 1)");
            if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT to_regtype('vector') IS NOT NULL", Boolean.class))) {
                throw new IllegalStateException("请先在知识库数据库启用 pgvector 扩展（CREATE EXTENSION vector）");
            }
            new ResourceDatabasePopulator(new ClassPathResource("db/kb-etl.sql")).execute(dataSource);
        });
    }
}
