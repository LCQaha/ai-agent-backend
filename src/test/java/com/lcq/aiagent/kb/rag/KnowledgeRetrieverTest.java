package com.lcq.aiagent.kb.rag;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.rag.Query;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class KnowledgeRetrieverTest {
    private final EmbeddingModel embeddings = mock(EmbeddingModel.class);
    private final String model = "query-test-" + UUID.randomUUID();
    private final Query query = new Query("测试查询");
    private JdbcTemplate jdbc;

    @Test
    void rejectsInvalidQueryEmbeddingsBeforeCallingTheDatabase() {
        var db = mock(JdbcTemplate.class);
        var retriever = new KnowledgeRetriever(db, embeddings, model, 5);
        when(embeddings.embed(query.text())).thenReturn(null, new float[0], new float[]{0, 0}, new float[]{Float.NaN});
        for (int i = 0; i < 4; i++) assertThrows(IllegalStateException.class, () -> retriever.retrieve(query));
        verifyNoInteractions(db);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "KB_ETL_TEST_JDBC_URL", matches = ".+")
    void retrievesRankedCurrentChunksAndExcludesUnusableCandidates() {
        withTestDatabase(() -> {
            UUID doc = document("cosmetics", "products/a.md");
            UUID current = version(doc, "READY", "INDEXED", model, true);
            chunk(current, 0, "50 ml", "[0.8,0.6]");
            chunk(current, 1, "30 ml", "[1,0]");
            chunk(current, 2, "无方向", "[0,0]");
            chunk(current, 3, "其他维数", "[1,0,0]");
            chunk(current, 4, "较远的候选", "[0,1]");
            UUID second = version(document("cosmetics", "products/b.md"), "READY", "INDEXED", model, true);
            chunk(second, 0, "另一产品", "[1,0]");
            chunk(version(doc, "READY", "INDEXED", model, false), 0, "历史版本", "[1,0]");
            chunk(version(document("cosmetics", "wrong-model"), "READY", "INDEXED", "other", true), 0, "其他模型", "[1,0]");
            chunk(version(document("cosmetics", "partial"), "READY", "PROCESSING", model, true), 0, "半成品", "[1,0]");
            chunk(version(document("cosmetics", "failed"), "READY", "FAILED", model, true), 0, "失败索引", "[1,0]");
            chunk(version(document("cosmetics", "unverified"), "VERIFYING", "INDEXED", model, true), 0, "待核验", "[1,0]");
            chunk(version(document("another-library", "a.md"), "READY", "INDEXED", model, true), 0, "其他知识库", "[1,0]");

            when(embeddings.embed(query.text())).thenReturn(new float[]{1, 0});
            var hits = new KnowledgeRetriever(jdbc, embeddings, model, 3).retrieve(query);
            assertEquals(List.of("30 ml", "另一产品", "50 ml"), hits.stream().map(Document::getText).toList());
            assertEquals(current + ":1", hits.get(0).getId());
            assertEquals(Map.of("path", model + "/products/a.md", "section", "规格", "lineStart", 8, "lineEnd", 10,
                    "ordinal", 1, "score", 1.0), hits.get(0).getMetadata());
            assertEquals(0.8, hits.get(2).getScore(), 0.0001);
            assertEquals(4, new KnowledgeRetriever(jdbc, embeddings, model, 50).retrieve(query).size());
            assertTrue(new KnowledgeRetriever(jdbc, embeddings, "absent-" + model, 5).retrieve(query).isEmpty());
        });
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "KB_ETL_TEST_JDBC_URL", matches = ".+")
    void resolvesPublishedAliasesAndRelatedEvidenceAcrossProductComparisons() {
        withTestDatabase(() -> {
            UUID firstDocument = document("cosmetics", "first.md");
            UUID first = version(firstDocument, "READY", "INDEXED", model, true);
            header(first, "id: alpha\ndoc_type: product\naliases: [碧岚, 月瓶]");
            snippet(first, 1, "风庭｜晨岚 / 外观", "椭圆瓶身", "[0,1]");
            snippet(first, 2, "风庭｜晨岚 / 规格", "另有 55 毫升装", "[0,1]");
            UUID card = version(document("cosmetics", "label.md"), "READY", "INDEXED", model, true);
            header(card, "id: alpha-label\ndoc_type: audit\nproduct_id: alpha");
            snippet(card, 1, "公开披露", "甘油", "[1,0]");
            UUID second = version(document("cosmetics", "second.md"), "READY", "INDEXED", model, true);
            header(second, "id: beta\ndoc_type: product\naliases: [晚星, 月瓶]");
            snippet(second, 1, "云泊｜晚星 / 包装", "软管", "[0.8,0.6]");
            UUID unrelated = version(document("cosmetics", "another.md"), "READY", "INDEXED", model, true);
            header(unrelated, "id: other\ndoc_type: product\naliases: [远山]");
            snippet(unrelated, 1, "云泊｜远山", "无关的高余弦候选", "[1,0]");

            when(embeddings.embed(anyString())).thenReturn(new float[]{1, 0});
            var retriever = new KnowledgeRetriever(jdbc, embeddings, model, 2);
            var question = new Query("碧岚和晚星都是什么包装？");
            var hits = retriever.retrieve(question);
            assertEquals(List.of(card + ":1", second + ":1"), hits.stream().map(Document::getId).toList());
            assertEquals(List.of(first.toString(), second.toString()), hits.stream()
                    .map(hit -> hit.getMetadata().get("productTaskId")).toList());
            assertEquals(List.of("alpha", "beta"), retriever.retrieve(new Query("月瓶")).stream()
                    .map(hit -> hit.getMetadata().get("productId")).toList());

            var context = new KnowledgeContextExpander(JdbcClient.create(jdbc), model, 12000).process(question, hits);
            assertTrue(context.stream().anyMatch(doc -> "另有 55 毫升装".equals(doc.getText())));
            assertTrue(context.stream().noneMatch(doc -> doc.getId().startsWith(unrelated.toString())));
            assertEquals(context.size(), context.stream().map(Document::getId).distinct().count());

            UUID replacement = version(firstDocument, "READY", "INDEXED", model, true);
            header(replacement, "id: gamma\ndoc_type: product\naliases: [碧岚]");
            snippet(replacement, 1, "新版 / 包装", "玻璃瓶", "[0,1]");
            var newHits = retriever.retrieve(new Query("碧岚"));
            assertEquals(List.of(replacement + ":1"), newHits.stream().map(Document::getId).toList());
            assertEquals("gamma", newHits.get(0).getMetadata().get("productId"));

            UUID added = version(document("cosmetics", "new.md"), "READY", "INDEXED", model, true);
            header(added, "id: new-product\ndoc_type: product\naliases: [叠翠]");
            snippet(added, 1, "新款 / 包装", "绿色瓶身", "[0,1]");
            assertEquals(added + ":1", retriever.retrieve(new Query("叠翠")).get(0).getId());
            jdbc.update("UPDATE public.kb_document SET current_task_id=NULL WHERE current_task_id=?", added);
            var afterRemoval = retriever.retrieve(new Query("叠翠"));
            assertFalse(afterRemoval.isEmpty());
            assertTrue(afterRemoval.stream().noneMatch(hit -> hit.getId().startsWith(added.toString())
                    || hit.getMetadata().containsKey("productId")));
        });
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "KB_ETL_TEST_JDBC_URL", matches = ".+")
    void supplementsNamedHitsWithDeclaredAndExplicitlyCitingGuides() {
        withTestDatabase(() -> {
            UUID main = version(document("cosmetics", "dossier.md"), "READY", "INDEXED", model, true);
            header(main, "id: north-star\ndoc_type: product\naliases: [北辰瓶]");
            snippet(main, 1, "星河｜北辰精华", "乳白色瓶身", "[0,1]");
            UUID linked = version(document("cosmetics", "linked.md"), "READY", "INDEXED", model, true);
            header(linked, "id: multi-guide\ndoc_type: selection\nproduct_ids: [north-star, missing]");
            snippet(linked, 1, "旅行装选择", "清单收录了便携版本", "[1,0]");
            snippet(linked, 2, "旅行装选择 / 北辰精华", "本款小瓶为限量供应", "[0,1]");
            UUID open = version(document("cosmetics", "unspecified.md"), "READY", "INDEXED", model, true);
            snippet(open, 0, "发布记录", "北辰瓶在七月推出了旅行装", "[1,0]");
            UUID distractor = version(document("cosmetics", "unrelated-description.md"), "READY", "INDEXED", model, true);
            snippet(distractor, 0, "旅行装选择", "与该商品无关", "[1,0]");
            when(embeddings.embed(anyString())).thenReturn(new float[]{1,0});
            var hits = new KnowledgeRetriever(jdbc, embeddings, model, 5).retrieve(new Query("北辰瓶有旅行装吗？"));
            assertEquals(Set.of(main + ":1", linked + ":1", linked + ":2", open + ":0"),
                    hits.stream().map(Document::getId).collect(java.util.stream.Collectors.toSet()));
            assertTrue(hits.stream().allMatch(hit -> List.of(main.toString()).equals(hit.getMetadata().get("relatedTaskIds"))));
            assertTrue(hits.stream().allMatch(hit -> Map.of(linked.toString(), List.of("旅行装选择 / 北辰精华"))
                    .equals(hit.getMetadata().get("relatedSections"))));
            assertTrue(hits.stream().filter(hit -> !hit.getId().startsWith(main.toString())).allMatch(hit ->
                    Boolean.TRUE.equals(hit.getMetadata().get("sharedEvidence"))));
        });
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "KB_ETL_TEST_JDBC_URL", matches = ".+")
    void reassemblesMetadataAcrossPhysicalLinesAndChunksBeforeReadingBlockStyleAliases() {
        withTestDatabase(() -> {
            UUID task = version(document("cosmetics", "blocks.md"), "READY", "INDEXED", model, true);
            metaPart(task, 0, 2, 3, "id: morning\ndoc_type: product");
            metaPart(task, 1, 4, 4, "notes: " + "x".repeat(993));
            metaPart(task, 2, 4, 6, "continued\naliases:\n  - 云");
            metaPart(task, 3, 6, 7, "汀\n  - 水纹瓶");
            snippet(task, 4, "山海｜新款", "玻璃材质", "[1,0]");

            UUID guide = version(document("cosmetics", "linked-blocks.md"), "READY", "INDEXED", model, true);
            metaPart(guide, 0, 2, 4, "id: formats\ndoc_type: guide\nproduct_ids:");
            metaPart(guide, 1, 5, 6, "- morning\n- other");
            snippet(guide, 2, "档案补遗", "盒内配有说明书", "[1,0]");

            when(embeddings.embed(anyString())).thenReturn(new float[]{1, 0});
            var retriever = new KnowledgeRetriever(jdbc, embeddings, model, 5);
            for (var alias : List.of("云汀", "水纹瓶")) {
                var hits = retriever.retrieve(new Query(alias));
                assertEquals(Set.of(task + ":4", guide + ":2"), hits.stream()
                        .map(Document::getId).collect(java.util.stream.Collectors.toSet()));
                assertTrue(hits.stream().allMatch(hit -> "morning".equals(hit.getMetadata().get("productId"))));
            }
        });
    }

    private void metaPart(UUID task, int ordinal, int start, int end, String text) {
        jdbc.update("""
                INSERT INTO public.kb_etl_chunk(task_id,ordinal,text_content,section,line_start,line_end,embedding)
                VALUES (?,?,?,'文档元数据',?,?,'[1,0]'::vector)
                """, task, ordinal, text, start, end);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "KB_ETL_TEST_JDBC_URL", matches = ".+")
    void independentIdentifierSearchRecoversOutsideTheVectorPoolWithinTheRequestedBrand() {
        withTestDatabase(() -> {
            UUID source = version(document("cosmetics", "facts.md"), "READY", "INDEXED", model, true);
            header(source, "id: amber\ndoc_type: product");
            for (int ordinal = 1; ordinal <= 40; ordinal++) {
                snippet(source, ordinal, "银灰｜夜航", "常规货号说明，仅供参考", "[1,0]");
            }
            snippet(source, 41, "银灰｜夜航 / 编号", "XQ-4.7D 为砂色款", "[0,1]");
            snippet(source, 42, "银灰｜夜航 / 包装", "迷你单支净重 3.5 g", "[0,1]");
            snippet(source, 43, "银灰｜夜航 / 编号", "XQ-4.7D2 为独立货号", "[1,0]");
            snippet(source, 44, "银灰｜夜航 / 包装", "另一包装净重 13.5g", "[1,0]");
            snippet(source, 45, "银灰｜夜航 / 记录", "历史流水号 314", "[0,1]");
            UUID oldModel = version(document("cosmetics", "retired-model.md"), "READY", "INDEXED", "earlier-model", true);
            snippet(oldModel, 0, "银灰 / 编号", "银灰 XQ-4.7D 的货号说明", "[1,0]");
            UUID other = version(document("cosmetics", "other-brand.md"), "READY", "INDEXED", model, true);
            header(other, "id: violet\ndoc_type: product");
            snippet(other, 1, "风庭｜南山", "XQ-4.7D 为海蓝款；净重 3.5g", "[1,0]");

            when(embeddings.embed(anyString())).thenReturn(new float[]{1,0});
            var retriever = new KnowledgeRetriever(jdbc, embeddings, model, 2);
            var automatic = new KnowledgeRetriever(jdbc, embeddings, model, 2, RetrievalStrategy.AUTO, 32);
            for (var expected : Map.of("银灰 XQ-4.7D 的货号说明是什么？", source + ":41",
                    "银灰 3.5g 的是哪个包装", source + ":42",
                    "风庭牌的 XQ-4.7D 是什么颜色？", other + ":1").entrySet()) {
                var hits = retriever.retrieve(new Query(expected.getKey()));
                assertEquals(expected.getValue(), hits.get(0).getId());
                UUID foreign = expected.getValue().startsWith(source.toString()) ? other : source;
                assertTrue(hits.stream().noneMatch(hit -> hit.getId().startsWith(foreign.toString())));
                verify(embeddings, times(1)).embed(expected.getKey());
                assertTrue(hits.stream().noneMatch(hit -> hit.getId().startsWith(oldModel.toString())));
                assertEquals(hits, automatic.retrieve(new Query(expected.getKey())));
            }
            assertTrue(retriever.retrieve(new Query("314")).stream().noneMatch(hit -> hit.getId().equals(source + ":45")),
                    "A bare number must not promote an otherwise unrelated chunk past the semantic candidates.");
            assertEquals(List.of(source + ":45"), automatic.retrieve(new Query("314")).stream().map(Document::getId).toList());
        });
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "KB_ETL_TEST_JDBC_URL", matches = ".+")
    void textVectorContextKeepsTheSeedRankingAndAddsLinkedSourceText() {
        withTestDatabase(() -> {
            UUID product = version(document("cosmetics", "dossier.md"), "READY", "INDEXED", model, true);
            header(product, "id: alpine\ndoc_type: product\naliases: [霜岭]");
            snippet(product, 1, "霜岭 / 简介", "霜岭", "[1,0]");
            UUID label = version(document("cosmetics", "label.md"), "READY", "INDEXED", model, true);
            header(label, "id: label\nproduct_id: alpine");
            snippet(label, 1, "标签", "橙色外盒", "[0,1]");
            var question = new Query("霜岭");
            when(embeddings.embed(question.text())).thenReturn(new float[]{1, 0});
            var basic = new KnowledgeRetriever(jdbc, embeddings, model, 1, RetrievalStrategy.TEXT_VECTOR, 8);
            var linked = new KnowledgeRetriever(jdbc, embeddings, model, 1, RetrievalStrategy.TEXT_VECTOR_CONTEXT, 8);
            var seeds = basic.retrieve(question);
            assertEquals(1, seeds.size());
            assertEquals(seeds, linked.retrieve(question));
            var automatic = new KnowledgeRetriever(jdbc, embeddings, model, 1, RetrievalStrategy.AUTO, 8);
            assertEquals(seeds, automatic.retrieve(question));
            var expanded = new KnowledgeContextExpander(JdbcClient.create(jdbc), model, 12000,
                    RetrievalStrategy.TEXT_VECTOR_CONTEXT, new PublishedProductCatalog(jdbc, model)).process(question, seeds);
            assertEquals(seeds, expanded.subList(0, seeds.size()));
            assertTrue(expanded.stream().anyMatch(doc -> "橙色外盒".equals(doc.getText())));
        });
    }

    private void header(UUID task, String text) {
        snippet(task, 0, "文档元数据", text, "[1,0]");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "KB_ETL_TEST_JDBC_URL", matches = ".+")
    void expandsUnscopedHitsAroundOriginalOrdinalsWithinBudget() {
        withTestDatabase(() -> {
            UUID source = document("cosmetics", "guide.md");
            UUID task = version(source, "READY", "INDEXED", model, true);
            for (int i = 0; i < 7; i++) snippet(task, i, "同一章节", "第" + i + "段", "[1,0]");
            Document hit = Document.builder().id(task + ":3").text("第3段").metadata("ordinal", 3).build();
            var db = JdbcClient.create(jdbc);
            var expander = new KnowledgeContextExpander(db, model, 1000);
            var actual = expander.process(query, List.of(hit));
            assertEquals(List.of("第3段", "第1段", "第2段", "第4段", "第5段"),
                    actual.stream().map(Document::getText).toList());
            assertEquals(List.of(hit), new KnowledgeContextExpander(db, model, 1).process(query, List.of(hit)));
            version(source, "READY", "INDEXED", model, true);
            assertEquals(List.of(hit), expander.process(query, List.of(hit)));
        });
    }

    private void snippet(UUID task, int ordinal, String section, String text, String vector) {
        jdbc.update("""
                INSERT INTO public.kb_etl_chunk(task_id,ordinal,text_content,section,line_start,line_end,embedding)
                VALUES (?,?,?,?,8,10,?::vector)
                """, task, ordinal, text, section, vector);
    }

    private void withTestDatabase(Runnable run) {
        var data = new DriverManagerDataSource(System.getenv("KB_ETL_TEST_JDBC_URL"));
        jdbc = new JdbcTemplate(data);
        String database = jdbc.queryForObject("SELECT current_database()", String.class);
        assertTrue(List.of("kb_etl_test", "etlworker").contains(database), "请使用独立的 ETL 测试库");
        new TransactionTemplate(new DataSourceTransactionManager(data)).executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            jdbc.execute("SELECT pg_advisory_xact_lock(610244, 1)");
            new ResourceDatabasePopulator(new ClassPathResource("db/kb-upload.sql")).execute(data);
            if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT to_regclass('public.kb_document') IS NULL", Boolean.class))) {
                new ResourceDatabasePopulator(new ClassPathResource("db/kb-documents.sql")).execute(data);
            }
            new ResourceDatabasePopulator(new ClassPathResource("db/kb-etl.sql")).execute(data);

            run.run();
        });
    }

    private UUID document(String library, String path) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO public.kb_document(document_id,kb_id,relative_path) VALUES (?,?,?)",
                id, library, model + "/" + path);
        return id;
    }

    private UUID version(UUID document, String uploadState, String indexState, String embeddingModel, boolean current) {
        UUID task = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO public.kb_import_task(task_id,document_id,task_token_hash,original_name,bucket,object_key,
                    content_type,expected_size,state,upload_mode,part_size)
                VALUES (?,?,'test','a.md','test',?,'text/markdown',10,?,'single',0)
                """, task, document, task.toString(), uploadState);
        if (current) jdbc.update("UPDATE public.kb_document SET current_task_id=? WHERE document_id=?", task, document);
        jdbc.update("INSERT INTO public.kb_etl_job(task_id,document_id,state,model) VALUES (?,?,?,?)",
                task, document, indexState, embeddingModel);
        return task;
    }

    private void chunk(UUID task, int ordinal, String text, String vector) {
        jdbc.update("""
                INSERT INTO public.kb_etl_chunk(task_id,ordinal,text_content,section,line_start,line_end,embedding)
                VALUES (?,?,?,'规格',8,10,?::vector)
                """, task, ordinal, text, vector);
    }
}
