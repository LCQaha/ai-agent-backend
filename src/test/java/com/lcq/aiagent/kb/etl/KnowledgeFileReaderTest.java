package com.lcq.aiagent.kb.etl;

import static org.assertj.core.api.Assertions.*;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class KnowledgeFileReaderTest {
    final KnowledgeFileReader reader = new KnowledgeFileReader();

    List<KnowledgeFileReader.Chunk> chunks(String path, String content) throws IOException {
        var list = new ArrayList<KnowledgeFileReader.Chunk>();
        reader.read(path, new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)), list::add);
        return list;
    }

    @Test void markdownPreservesIndividualObservationsAndPhysicalLocations() throws IOException {
        var rows = chunks("产品/小蜜罐.MD", """
                # 小蜜罐
                ## 历史报价
                |日期|金额|出处|
                |---|---:|---|
                |2026-11-15|339|[官网](https://example.org/old)|
                |2026-11-29|349|[官网](https://example.org/new)|
                """);
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0)).isEqualTo(new KnowledgeFileReader.Chunk(
                "|日期|金额|出处|\n|2026-11-15|339|[官网](https://example.org/old)|", "小蜜罐 / 历史报价", 5, 5));
        assertThat(rows.get(1).lineStart()).isEqualTo(6);
    }

    @Test void jsonLinesKeepRecordIdentityAndSourceWithoutSerializingTheEnvelope() throws IOException {
        var rows = chunks("vector-corpus.jsonl", "\uFEFF{\"id\":\"a\",\"path\":\"a.md\",\"section\":\"报价\",\"text\":\"小蜜罐 349 元\",\"source_urls\":[\"https://example.org/a\"]}\r\n\n{\"text\":\"补充说明\"}");
        assertThat(rows).containsExactly(
                new KnowledgeFileReader.Chunk("小蜜罐 349 元\nhttps://example.org/a", "a.md · 报价 · a", 1, 1),
                new KnowledgeFileReader.Chunk("补充说明", "", 3, 3));
    }

    @Test void rejectsMalformedJsonIncludingTrailingValuesAtItsOriginalLine() {
        for (String bad : new String[]{"{}", "[]", "{\"text\":123}", "{\"text\":\"a\"}{}", "{oops"}) {
            assertThatThrownBy(() -> chunks("x.jsonl", "\n" + bad)).isInstanceOf(IOException.class).hasMessageContaining("第 2 行");
        }
    }

    @Test void longLinesHaveBoundedChunksAndNeverSplitASurrogatePair() throws IOException {
        String text = "甲".repeat(999) + "💄" + "乙".repeat(123);
        var rows = chunks("notes.txt", text);
        assertThat(rows).hasSize(2).allSatisfy(row -> assertThat(row.text().length()).isLessThanOrEqualTo(1000));
        assertThat(rows.get(0).text()).endsWith("甲");
        assertThat(rows.get(1).text()).startsWith("💄");
        assertThat(rows.get(0).text() + rows.get(1).text()).isEqualTo(text);
        assertThatThrownBy(() -> chunks("bad.txt", "x".repeat(256 * 1024 + 1))).hasMessageContaining("行过长");
    }

    @Test void codeFenceDoesNotCreateFakeSectionAndLineEndingsDoNotMoveCitations() throws IOException {
        var rows = chunks("note.markdown", "# 正文\r\n~~~txt\r# 在代码中\r~~~\r\n\r\n尾段");
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0)).isEqualTo(new KnowledgeFileReader.Chunk("~~~txt\n# 在代码中\n~~~", "正文", 2, 4));
        assertThat(rows.get(1)).isEqualTo(new KnowledgeFileReader.Chunk("尾段", "正文", 6, 6));
        assertThat(KnowledgeFileReader.supports("a.md/image.png")).isFalse();
        assertThat(KnowledgeFileReader.supports("txt")).isFalse();
    }
}
