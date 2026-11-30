package com.lcq.aiagent.kb.files;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DocumentPathTest {
    @Test
    void unicodeEquivalentFilesShareOneLibraryPath() {
        assertEquals("资料/café/README.md", DocumentRepository.normalizePath("资料/cafe\u0301/README.md"));
        assertEquals("docs/%_/README.md", DocumentRepository.normalizePath("docs/%_/README.md"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/a", "a/../b", "./b", "a//b", "a/", "a/ /b", "a\\b", "C:/b"})
    void rejectsAmbiguousOrAbsolutePaths(String path) {
        assertThrows(ResponseStatusException.class, () -> DocumentRepository.normalizePath(path));
    }
}
