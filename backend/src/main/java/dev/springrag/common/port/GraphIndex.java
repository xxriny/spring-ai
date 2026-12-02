package dev.springrag.common.port;

import java.util.List;
import java.util.UUID;
import org.springframework.ai.document.Document;

/** 공용 문서의 근거 관계 색인과 제한된 관계 탐색 계약이다. */
public interface GraphIndex {
    /** 원문 청크에 의해 뒷받침되는 관계다. */
    record Relation(String source, String predicate, String target, String quote, String chunkId) {}

    /**
     * 문서의 현재 청크를 조회한다.
     * @param documentId 공용 문서 ID
     * @return 청크 ID 순서의 원문 청크
     */
    List<Document> sourceChunks(UUID documentId);

    /**
     * 공용 문서의 관계를 한 번에 교체한다.
     * @param documentId 공용 문서 ID
     * @param relations 근거가 검증된 관계
     * @param extractorModel 추출 모델 식별자
     */
    void replaceShared(UUID documentId, List<Relation> relations, String extractorModel);

    /**
     * 공용 문서의 시작 청크에서 관계를 따라 근거 청크를 찾는다.
     * @param seedChunkIds 기존 검색에서 나온 청크 ID
     * @param hops 최대 관계 단계 수
     * @param limit 최대 근거 청크 수
     * @return 권한이 확인된 공용 원문 청크
     */
    List<Document> expandShared(List<String> seedChunkIds, int hops, int limit);
}
