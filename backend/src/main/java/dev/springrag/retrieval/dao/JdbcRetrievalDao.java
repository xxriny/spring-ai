package dev.springrag.retrieval.dao;
import dev.springrag.retrieval.port.RetrievalDao;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.springrag.common.config.LocalEmbeddingConfig;
import java.util.List;
import java.util.Map;
import java.util.ArrayList;
import org.springframework.ai.document.Document;
import org.springframework.boot.context.event.ApplicationStartedEvent;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcRetrievalDao implements RetrievalDao {
    private static final String COLUMNS = "SELECT id,content,metadata FROM vector_store WHERE ";
    private final JdbcTemplate db;
    private final String embeddingModelId;
    private final ObjectMapper json = new ObjectMapper();
    private final RowMapper<Document> mapper = (rs, row) ->
        new Document(rs.getString("id"), rs.getString("content"), metadata(rs.getString("metadata")));

    /**
     * 현재 배포 모델의 색인 식별자로 검색 DAO를 연결한다.
     * @param db 검색용 JDBC 연결
     * @param embeddingModelId 현재 모델 이름과 임베딩 차원 식별자
     */
    @Autowired public JdbcRetrievalDao(JdbcTemplate db, @Value("${app.embedding-model-id}") String embeddingModelId) {
        this.db = db;
        this.embeddingModelId = embeddingModelId;
    }

    /**
     * 로컬 모델을 쓰는 직접 호출자를 위한 검색 DAO를 연결한다.
     * @param db 검색용 JDBC 연결
     */
    public JdbcRetrievalDao(JdbcTemplate db) {
        this(db, LocalEmbeddingConfig.EMBEDDING_ID);
    }

    /**
     * 현재 모델과 다른 벡터가 있으면 시작을 거부하고 BM25 색인을 준비한다.
     * @throws IllegalStateException 현재 모델과 다른 임베딩 문서가 있는 경우
     */
    @EventListener(ApplicationStartedEvent.class)
    public void initializeIndex() {
        Long incompatible = db.queryForObject("SELECT count(*) FROM vector_store WHERE metadata->>'embeddingModel' IS DISTINCT FROM ?",
            Long.class, embeddingModelId);
        if (incompatible != null && incompatible > 0)
            throw new IllegalStateException("현재 임베딩 모델과 다른 문서가 있습니다. DB를 백업하고 " + embeddingModelId + "로 재색인한 뒤 시작하세요");
        db.execute("CREATE EXTENSION IF NOT EXISTS pg_search");
        db.execute("CREATE INDEX IF NOT EXISTS vector_store_bm25_idx ON vector_store USING paradedb (id, content)");
    }

    @Override public List<Document> bm25(String query, String scope, String owner, int limit) {
        String sql = COLUMNS + "content ||| ? AND metadata->>'scope'=? "
            + ("PRIVATE".equals(scope) ? "AND metadata->>'ownerId'=? " : "")
            + "ORDER BY pdb.score(id) DESC LIMIT ?";
        return "PRIVATE".equals(scope)
            ? db.query(sql, mapper, query, scope, owner, limit)
            : db.query(sql, mapper, query, scope, limit);
    }

    /**
     * 같은 문서의 인접 청크와 표 셀에 연결된 긴 열 제목을 권한 범위 안에서 조회한다.
     *
     * @param anchor 검색된 기준 청크
     * @param scope 공용 또는 개인 문서 범위
     * @param owner 개인 문서의 인증된 소유자
     * @return 접근 가능한 인접 청크와 같은 표·열의 제목 청크
     */
    @Override public List<Document> neighbors(Document anchor, String scope, String owner) {
        Map<String, Object> metadata = anchor.getMetadata();
        Object documentId = metadata.get("documentId"), chunkOrder = metadata.get("chunkOrder");
        if (documentId == null || chunkOrder == null) return List.of();
        int order = chunkOrder instanceof Number number ? number.intValue() : Integer.parseInt(chunkOrder.toString());
        boolean tableCell = "CELL".equals(metadata.get("tablePart")) && metadata.get("page_number") != null
            && metadata.get("tableIndex") != null && metadata.get("columnIndex") != null;
        String sql = COLUMNS + "metadata->>'documentId'=? AND (metadata->>'chunkOrder' IN (?,?)"
            + (tableCell ? " OR (metadata->>'tablePart'='HEADER' AND metadata->>'page_number'=? "
                + "AND metadata->>'tableIndex'=? AND metadata->>'columnIndex'=?)" : "")
            + ") AND metadata->>'scope'=? " + ("PRIVATE".equals(scope) ? "AND metadata->>'ownerId'=? " : "");
        List<Object> args = new ArrayList<>(List.of(documentId.toString(), String.valueOf(order - 1), String.valueOf(order + 1)));
        if (tableCell) {
            args.add(String.valueOf(metadata.get("page_number")));
            args.add(String.valueOf(metadata.get("tableIndex")));
            args.add(String.valueOf(metadata.get("columnIndex")));
        }
        args.add(scope);
        if ("PRIVATE".equals(scope)) args.add(owner);
        return db.query(sql, mapper, args.toArray());
    }

    private Map<String, Object> metadata(String value) {
        try { return json.readValue(value, new TypeReference<Map<String, Object>>() {}); }
        catch (JsonProcessingException e) { throw new IllegalStateException("검색 메타데이터를 읽을 수 없습니다", e); }
    }
}
