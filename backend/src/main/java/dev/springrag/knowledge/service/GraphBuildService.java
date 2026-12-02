package dev.springrag.knowledge.service;

import dev.springrag.common.port.GraphIndex;
import dev.springrag.knowledge.port.GraphRelationExtractor;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

/** 로컬에서 공용 문서의 근거 관계를 색인하는 서비스다. */
@Service
@Profile("local")
public class GraphBuildService {
    private static final Set<String> PREDICATES = Set.of("USES", "DEPENDS_ON", "PROVIDES", "CONFIGURES", "STORES", "RELATED_TO");
    private final GraphIndex index;
    private final GraphRelationExtractor extractor;

    /**
     * 그래프 저장소와 추출기를 연결한다.
     * @param index 관계 저장소
     * @param extractor 로컬 모델 추출기
     */
    public GraphBuildService(GraphIndex index, GraphRelationExtractor extractor) {
        this.index = index;
        this.extractor = extractor;
    }

    /**
     * 공용 문서의 관계를 원문 근거가 있는 결과로 교체한다.
     * @param documentId 공용 문서 ID
     * @param maxChunks 이번 실행에서 허용할 최대 모델 호출 수
     * @return 저장한 관계 수
     * @throws IllegalArgumentException 문서가 없거나 호출 상한을 넘는 경우
     */
    public int buildShared(UUID documentId, int maxChunks) {
        if (maxChunks < 1 || maxChunks > 100) throw new IllegalArgumentException("모델 호출 상한은 1~100이어야 합니다");
        var chunks = index.sourceChunks(documentId);
        if (chunks.isEmpty()) throw new IllegalArgumentException("공용 문서 청크가 없습니다");
        if (chunks.size() > maxChunks) throw new IllegalArgumentException("청크 수가 모델 호출 상한을 넘습니다: " + chunks.size());
        List<GraphIndex.Relation> valid = new ArrayList<>();
        Set<String> unique = new LinkedHashSet<>();
        int rejected = 0;
        for (var chunk : chunks) {
            for (var relation : extractor.extract(chunk).stream().limit(20).toList()) {
                if (relation == null || relation.quote() == null || relation.quote().isBlank()
                    || !chunk.getText().contains(relation.quote())) { rejected++; continue; }
                String source = key(relation.source()), target = key(relation.target());
                String predicate = relation.predicate() == null ? "" : relation.predicate().strip().toUpperCase(Locale.ROOT);
                if (source.isEmpty() || target.isEmpty() || source.equals(target) || !PREDICATES.contains(predicate)) {
                    rejected++; continue;
                }
                String identity = source + '\u0000' + predicate + '\u0000' + target + '\u0000' + chunk.getId();
                if (unique.add(identity)) valid.add(new GraphIndex.Relation(source, predicate, target,
                    relation.quote(), chunk.getId()));
            }
        }
        if (valid.isEmpty() && rejected > 0)
            throw new IllegalArgumentException("원문으로 확인된 관계가 없어 기존 그래프를 유지합니다");
        if (valid.isEmpty()) return 0;
        index.replaceShared(documentId, valid, extractor.modelId());
        return valid.size();
    }

    private static String key(String value) {
        if (value == null) return "";
        String normalized = Normalizer.normalize(value.strip(), Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        return normalized.length() <= 100 ? normalized : "";
    }
}
