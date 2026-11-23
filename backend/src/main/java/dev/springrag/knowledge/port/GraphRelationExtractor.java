package dev.springrag.knowledge.port;

import dev.springrag.common.port.GraphIndex;
import java.util.List;
import org.springframework.ai.document.Document;

/** 한 원문 청크에서 근거가 있는 개체 관계를 추출하는 포트다. */
@FunctionalInterface
public interface GraphRelationExtractor {
    /**
     * 원문 청크에서 관계 후보를 추출한다.
     * @param chunk 원문 청크
     * @return 근거 검증 전 관계 후보
     */
    List<GraphIndex.Relation> extract(Document chunk);

    /**
     * 추출 결과의 출처 모델을 식별한다.
     * @return 모델 ID
     */
    default String modelId() { return "unknown"; }
}
