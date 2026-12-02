package dev.springrag;

import static org.junit.jupiter.api.Assertions.*;

import dev.springrag.common.port.GraphIndex;
import dev.springrag.infrastructure.JdbcGraphIndex;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

class JdbcGraphIndexIT {
    @Test @DisplayName("공용 관계는 두 단계까지 근거를 확장하고 개인 문서는 노출하지 않는다")
    void traversesOnlySharedEvidence() {
        try (var postgres = new PostgreSQLContainer<>(DockerImageName.parse("postgres:17"))) {
            postgres.start();
            var data = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
            new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(data);
            var db = new JdbcTemplate(data);
            db.execute("CREATE TABLE vector_store(id text PRIMARY KEY, content text NOT NULL, metadata jsonb NOT NULL)");
            UUID first = document(db, "SHARED", null, "s1", "A uses B.");
            UUID second = document(db, "SHARED", null, "s2", "B provides C.");
            UUID privateDoc = document(db, "PRIVATE", "alice", "p1", "B stores secret.");
            var graph = new JdbcGraphIndex(db);
            graph.replaceShared(first, List.of(new GraphIndex.Relation("a", "USES", "b", "A uses B.", "s1")), "test-model");
            graph.replaceShared(second, List.of(new GraphIndex.Relation("b", "PROVIDES", "c", "B provides C.", "s2")), "test-model");
            assertThrows(IllegalArgumentException.class, () -> graph.replaceShared(privateDoc,
                List.of(new GraphIndex.Relation("b", "STORES", "secret", "B stores secret.", "p1")), "test-model"));

            assertEquals(List.of("s2"), graph.expandShared(List.of("s1"), 2, 5).stream().map(d -> d.getId()).toList());
            assertEquals(List.of("s2"), graph.expandShared(List.of("s1"), 2, 20).stream().map(d -> d.getId()).toList());
            db.update("DELETE FROM knowledge_document WHERE id=?", second);
            assertTrue(graph.expandShared(List.of("s1"), 2, 5).isEmpty());
        }
    }

    @Test @DisplayName("관계 근거는 해당 공용 문서의 실제 청크여야 한다")
    void rejectsForeignOrInventedEvidence() {
        try (var postgres = new PostgreSQLContainer<>(DockerImageName.parse("postgres:17"))) {
            postgres.start();
            var data = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
            new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(data);
            var db = new JdbcTemplate(data);
            db.execute("CREATE TABLE vector_store(id text PRIMARY KEY, content text NOT NULL, metadata jsonb NOT NULL)");
            UUID first = document(db, "SHARED", null, "s1", "A uses B.");
            document(db, "SHARED", null, "s2", "B provides C.");
            var graph = new JdbcGraphIndex(db);
            assertThrows(IllegalArgumentException.class, () -> graph.replaceShared(first,
                List.of(new GraphIndex.Relation("b", "PROVIDES", "c", "B provides C.", "s2")), "test-model"));
            assertThrows(IllegalArgumentException.class, () -> graph.replaceShared(first,
                List.of(new GraphIndex.Relation("a", "USES", "b", "invented", "s1")), "test-model"));
        }
    }

    @Test @DisplayName("그래프 근거는 청크 ID보다 가까운 관계를 먼저 반환한다")
    void nearestRelationPrecedesAlphabeticalChunkId() {
        try (var postgres = new PostgreSQLContainer<>(DockerImageName.parse("postgres:17"))) {
            postgres.start();
            var data = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
            new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(data);
            var db = new JdbcTemplate(data);
            db.execute("CREATE TABLE vector_store(id text PRIMARY KEY, content text NOT NULL, metadata jsonb NOT NULL)");
            UUID seed = document(db, "SHARED", null, "seed", "A uses B.");
            UUID near = document(db, "SHARED", null, "z-near", "B provides C.");
            UUID far = document(db, "SHARED", null, "a-far", "C depends on D.");
            var graph = new JdbcGraphIndex(db);
            graph.replaceShared(seed, List.of(new GraphIndex.Relation("a", "USES", "b", "A uses B.", "seed")), "test-model");
            graph.replaceShared(near, List.of(new GraphIndex.Relation("b", "PROVIDES", "c", "B provides C.", "z-near")), "test-model");
            graph.replaceShared(far, List.of(new GraphIndex.Relation("c", "DEPENDS_ON", "d", "C depends on D.", "a-far")), "test-model");

            assertEquals(List.of("z-near", "a-far"), graph.expandShared(List.of("seed"), 2, 20)
                .stream().map(d -> d.getId()).toList());
        }
    }

    private static UUID document(JdbcTemplate db, String scope, String owner, String chunkId, String content) {
        UUID id = UUID.randomUUID();
        db.update("INSERT INTO knowledge_document(id,scope,owner_id,title,sha256) VALUES (?,?,?,?,?)",
            id, scope, owner, chunkId, "0".repeat(64));
        db.update("INSERT INTO knowledge_chunk(document_id,chunk_id) VALUES (?,?)", id, chunkId);
        db.update("INSERT INTO vector_store(id,content,metadata) VALUES (?,?,?::jsonb)", chunkId, content,
            "{\"documentId\":\"" + id + "\",\"scope\":\"" + scope + "\",\"ownerId\":\"" + (owner == null ? "" : owner) + "\"}");
        return id;
    }
}
