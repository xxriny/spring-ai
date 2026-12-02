package dev.springrag.infrastructure;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class OllamaGraphRelationExtractorTest {
    @Test @DisplayName("모델의 관계 JSON에서 허용된 네 필드를 읽는다")
    void parsesRelations() {
        var result = OllamaGraphRelationExtractor.parse("""
            {"relations":[{"source":"Spring AI","predicate":"USES","target":"Ollama","quote":"Spring AI uses Ollama."}]}
            """);
        assertEquals(1, result.size());
        assertEquals("Spring AI", result.get(0).source());
        assertEquals("Spring AI uses Ollama.", result.get(0).quote());
    }

    @Test @DisplayName("잘못된 모델 출력은 색인 교체 전에 실패한다")
    void rejectsMalformedOutput() {
        assertThrows(IllegalArgumentException.class, () -> OllamaGraphRelationExtractor.parse("```json\n{}\n```"));
        assertThrows(IllegalArgumentException.class, () -> OllamaGraphRelationExtractor.parse("{\"relations\":{}}"));
    }
}
