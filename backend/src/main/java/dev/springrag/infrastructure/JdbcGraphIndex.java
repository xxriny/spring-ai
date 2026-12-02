package dev.springrag.infrastructure;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.springrag.common.port.GraphIndex;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.ai.document.Document;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** 관계 근거를 기존 문서 청크와 함께 PostgreSQL에 저장한다. */
@Repository
public class JdbcGraphIndex implements GraphIndex {
    private final JdbcTemplate db;
    private final ObjectMapper json = new ObjectMapper();

    /**
     * JDBC 연결을 구성한다.
     * @param db 문서와 벡터 저장소의 JDBC 접근자
     */
    public JdbcGraphIndex(JdbcTemplate db) { this.db = db; }

    @Override public List<Document> sourceChunks(UUID documentId) {
        return db.query("SELECT v.id::text,v.content,v.metadata::text FROM knowledge_chunk c "
            + "JOIN knowledge_document d ON d.id=c.document_id "
            + "JOIN vector_store v ON v.id::text=c.chunk_id WHERE d.id=? AND d.scope='SHARED' ORDER BY c.chunk_id",
            (rs, row) -> document(rs.getString(1), rs.getString(2), rs.getString(3)), documentId);
    }

    @Override @Transactional public void replaceShared(UUID documentId, List<Relation> relations, String extractorModel) {
        Integer count = db.queryForObject("SELECT count(*) FROM knowledge_document WHERE id=? AND scope='SHARED'", Integer.class, documentId);
        if (count == null || count != 1) throw new IllegalArgumentException("공용 문서를 찾을 수 없습니다");
        if (extractorModel == null || extractorModel.isBlank() || extractorModel.length() > 120)
            throw new IllegalArgumentException("추출 모델 식별자가 올바르지 않습니다");
        for (Relation relation : relations) {
            if (relation == null || relation.source() == null || relation.target() == null || relation.predicate() == null
                || relation.quote() == null || relation.chunkId() == null)
                throw new IllegalArgumentException("관계에 필수 값이 없습니다");
            var contents = db.query("SELECT v.content FROM knowledge_chunk c JOIN vector_store v ON v.id::text=c.chunk_id "
                + "WHERE c.document_id=? AND c.chunk_id=?", (rs, row) -> rs.getString(1), documentId, relation.chunkId());
            if (contents.size() != 1 || !contents.get(0).contains(relation.quote()))
                throw new IllegalArgumentException("관계 근거가 해당 문서 청크에 없습니다");
        }
        db.update("DELETE FROM graph_relation WHERE document_id=?", documentId);
        for (Relation relation : relations) db.update("INSERT INTO graph_relation "
            + "(document_id,evidence_chunk_id,source_key,predicate,target_key,evidence_quote,extractor_model) "
            + "VALUES (?,?,?,?,?,?,?)", documentId, relation.chunkId(), relation.source(), relation.predicate(),
            relation.target(), relation.quote(), extractorModel);
    }

    @Override public List<Document> expandShared(List<String> seedChunkIds, int hops, int limit) {
        if (seedChunkIds.isEmpty()) return List.of();
        if (seedChunkIds.size() > 10 || hops < 1 || hops > 2 || limit < 1 || limit > 20)
            throw new IllegalArgumentException("그래프 탐색 범위가 올바르지 않습니다");
        String placeholders = String.join(",", Collections.nCopies(seedChunkIds.size(), "?"));
        String sql = "WITH RECURSIVE reachable(entity,depth) AS ("
            + "SELECT r.source_key,0 FROM graph_relation r JOIN knowledge_document d ON d.id=r.document_id "
            + "WHERE d.scope='SHARED' AND r.evidence_chunk_id IN (" + placeholders + ") "
            + "UNION SELECT r.target_key,0 FROM graph_relation r JOIN knowledge_document d ON d.id=r.document_id "
            + "WHERE d.scope='SHARED' AND r.evidence_chunk_id IN (" + placeholders + ") "
            + "UNION SELECT CASE WHEN r.source_key=w.entity THEN r.target_key ELSE r.source_key END,w.depth+1 "
            + "FROM reachable w JOIN graph_relation r ON r.source_key=w.entity OR r.target_key=w.entity "
            + "JOIN knowledge_document d ON d.id=r.document_id WHERE d.scope='SHARED' AND w.depth<?) "
            + "SELECT v.id::text,v.content,v.metadata::text FROM ("
            + "SELECT r.evidence_chunk_id,MIN(w.depth) AS distance FROM graph_relation r "
            + "JOIN knowledge_document d ON d.id=r.document_id "
            + "JOIN reachable w ON (r.source_key=w.entity OR r.target_key=w.entity) AND w.depth<? "
            + "WHERE d.scope='SHARED' AND r.evidence_chunk_id NOT IN (" + placeholders + ") "
            + "GROUP BY r.evidence_chunk_id) ranked "
            + "JOIN vector_store v ON v.id::text=ranked.evidence_chunk_id "
            + "ORDER BY ranked.distance,v.id::text LIMIT ?";
        List<Object> args = new ArrayList<>(seedChunkIds);
        args.addAll(seedChunkIds);
        args.add(hops);
        args.add(hops);
        args.addAll(seedChunkIds);
        args.add(limit);
        return db.query(sql, (rs, row) -> document(rs.getString(1), rs.getString(2), rs.getString(3)), args.toArray());
    }

    private Document document(String id, String content, String rawMetadata) {
        try { return new Document(id, content, json.readValue(rawMetadata, new TypeReference<Map<String, Object>>() {})); }
        catch (JsonProcessingException e) { throw new IllegalStateException("청크 메타데이터를 읽을 수 없습니다", e); }
    }
}
