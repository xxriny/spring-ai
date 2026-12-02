package dev.springrag;

import static org.junit.jupiter.api.Assertions.*;

import dev.springrag.common.port.GraphIndex;
import dev.springrag.knowledge.port.GraphRelationExtractor;
import dev.springrag.knowledge.service.GraphBuildService;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

class GraphBuildServiceTest {
    @Test @DisplayName("원문에 없는 관계는 저장하지 않고 근거가 있는 관계만 정규화한다")
    void onlyGroundedRelationsAreSaved() {
        UUID documentId = UUID.randomUUID();
        AtomicReference<List<GraphIndex.Relation>> saved = new AtomicReference<>();
        GraphIndex index = new StubIndex(List.of(new Document("chunk-1", "ChatClient uses MessageChatMemoryAdvisor.",
            Map.of("scope", "SHARED"))), saved);
        GraphRelationExtractor extractor = chunk -> List.of(
            new GraphIndex.Relation(" ChatClient ", "USES", " MessageChatMemoryAdvisor ",
                "ChatClient uses MessageChatMemoryAdvisor.", chunk.getId()),
            new GraphIndex.Relation("ChatClient", "USES", "Other", "not in the source", chunk.getId()));

        int count = new GraphBuildService(index, extractor).buildShared(documentId, 1);

        assertEquals(1, count);
        assertEquals("chatclient", saved.get().get(0).source());
        assertEquals("messagechatmemoryadvisor", saved.get().get(0).target());
        assertEquals("USES", saved.get().get(0).predicate());
    }

    @Test @DisplayName("호출 예산보다 청크가 많으면 추출 전에 중단한다")
    void chunkBudgetStopsBeforeExtraction() {
        GraphIndex index = new StubIndex(List.of(
            new Document("one", "first", Map.of()), new Document("two", "second", Map.of())), new AtomicReference<>());
        GraphRelationExtractor extractor = chunk -> { throw new AssertionError("model called"); };
        assertThrows(IllegalArgumentException.class,
            () -> new GraphBuildService(index, extractor).buildShared(UUID.randomUUID(), 1));
    }

    @Test @DisplayName("모델이 근거 없는 관계만 내면 기존 그래프를 교체하지 않는다")
    void invalidRelationsDoNotEraseExistingGraph() {
        AtomicReference<List<GraphIndex.Relation>> saved = new AtomicReference<>();
        GraphIndex index = new StubIndex(List.of(new Document("one", "실제 원문", Map.of())), saved);
        GraphRelationExtractor extractor = chunk -> List.of(
            new GraphIndex.Relation("A", "USES", "B", "원문에 없는 문장", null));
        assertThrows(IllegalArgumentException.class,
            () -> new GraphBuildService(index, extractor).buildShared(UUID.randomUUID(), 1));
        assertNull(saved.get());
    }

    @Test @DisplayName("모델이 빈 관계 목록을 반환해도 기존 그래프를 교체하지 않는다")
    void emptyExtractionDoesNotEraseExistingGraph() {
        AtomicReference<List<GraphIndex.Relation>> saved = new AtomicReference<>();
        GraphIndex index = new StubIndex(List.of(new Document("one", "A uses B.", Map.of())), saved);
        GraphRelationExtractor extractor = chunk -> List.of();

        assertEquals(0, new GraphBuildService(index, extractor).buildShared(UUID.randomUUID(), 1));
        assertNull(saved.get());
    }

    private record StubIndex(List<Document> chunks, AtomicReference<List<GraphIndex.Relation>> saved) implements GraphIndex {
        @Override public List<Document> sourceChunks(UUID documentId) { return chunks; }
        @Override public void replaceShared(UUID documentId, List<Relation> relations, String extractorModel) { saved.set(relations); }
        @Override public List<Document> expandShared(List<String> seedChunkIds, int hops, int limit) { return List.of(); }
    }
}
