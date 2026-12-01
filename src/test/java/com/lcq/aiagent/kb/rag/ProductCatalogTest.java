package com.lcq.aiagent.kb.rag;

import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ProductCatalogTest {
    @Test
    void longestAliasWinsAtEachOccurrenceAndLatinNamesRespectWordBoundaries() {
        var a = header("a", "[月瓶, ABC]", "银灰｜远岸精露");
        var b = header("b", "[大月瓶]", "金色｜山巅乳");
        var catalog = new ProductCatalog(List.of(a, b));

        assertEquals(Set.of(b.task()), catalog.match("我想看大月瓶").tasks().keySet());
        assertEquals(Set.of(a.task(), b.task()), catalog.match("大月瓶和月瓶有什么区别").tasks().keySet());
        assertEquals(Set.of(a.task()), catalog.match("测评ａｂｃ！").tasks().keySet());
        assertTrue(catalog.match("rabc ABCD").tasks().isEmpty());
        assertEquals(Set.of(a.task()), catalog.match("远岸精露").tasks().keySet());
    }

    @Test
    void duplicatePublishedCopiesShareOneEntityWithoutLosingTheirDifferentAliases() {
        var first = header("same-id", "[月瓶]", "银灰｜远岸精露");
        var copy = header("same-id", "[银瓶]", "银灰｜远岸精露");
        var catalog = new ProductCatalog(List.of(first, copy));
        var match = catalog.match("银瓶与月瓶");
        assertEquals(Set.of(first.task(), copy.task()), match.tasks().keySet());
        assertEquals(List.of(new ProductCatalog.Product("same-id", first.task())), match.products());
    }

    @Test
    void identifiesOmittedWordsAndReorderedTermsWithoutTreatingBrandOrCategoryAsAProduct() {
        var a = header("first", "[月瓶, Silver Dawn Mist]", "银灰｜银灰月影细雾精露");
        var b = header("second", "[月瓶]", "风庭｜风庭海岸轻柔精露");
        var catalog = new ProductCatalog(List.of(a, b));
        assertEquals(Set.of(a.task()), catalog.match("Dawn 系列 Silver 哪个市场有？").tasks().keySet());
        assertEquals(Set.of(b.task()), catalog.match("风庭的月瓶还有吗？").tasks().keySet());
        assertTrue(catalog.match("精露一般怎么保存？").tasks().isEmpty());
    }

    @Test
    void borrowsAFamilyMentionOnlyWhenRemainingWordsDistinguishTheSecondProduct() {
        var first = header("day", "[Lumen Blue]", "青岚｜星系列");
        var evening = header("night", "[Lumen Blue Silk Night]", "青岚｜月系列");
        var neutral = header("plain", "[Lumen Blue Silk Mist]", "青岚｜雾系列");
        var catalog = new ProductCatalog(List.of(first, evening, neutral));
        assertEquals(Set.of(first.task(), evening.task()),
                catalog.match("青岚的 Lumen Blue 和 Night 版差在哪？").tasks().keySet());
        assertEquals(Set.of(first.task()), catalog.match("青岚的 Lumen Blue 售价如何？").tasks().keySet());
    }

    @Test
    void malformedOptionalMetadataDoesNotDiscardValidProductNames() {
        var task = UUID.randomUUID();
        var header = new ProductCatalog.Header(task,
                "id: unique\ndoc_type: product\naliases: [truncated\nignored: [partial", "银灰｜远岸精露");
        var catalog = new ProductCatalog(List.of(header));
        assertEquals(Set.of(task), catalog.match("远岸精露").tasks().keySet());
    }

    @Test
    void openQuestionsPromoteMatchingSectionsAndKeepDenseOrderWithoutMatchingTerms() {
        var broad = Document.builder().id("other").text("普通说明").metadata("section", "产品介绍").build();
        var technical = Document.builder().id("technical").text("以克为单位").metadata("section", "净重").build();
        var original = List.of(broad, technical);
        assertEquals(List.of(technical, broad), EvidenceRanking.fuse("净重是多少", original));
        assertEquals(original, EvidenceRanking.fuse("UV SPF", original));
    }

    private static ProductCatalog.Header header(String id, String aliases, String title) {
        return new ProductCatalog.Header(UUID.randomUUID(), "id: " + id + "\ndoc_type: product\naliases: " + aliases, title);
    }
}
