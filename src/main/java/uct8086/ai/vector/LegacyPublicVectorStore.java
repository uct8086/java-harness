package uct8086.ai.vector;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

/**
 * Delete-only adapter over the legacy {@code public.vector_store} table (Spring AI
 * PgVectorStore schema). Used exclusively by the legacy knowledge migration endpoint to
 * remove already-migrated rows; new writes always go to the derived index table.
 *
 * <p>The legacy table is never created or modified by this adapter and old data is not
 * touched except for explicit rows deleted by the migration flow.
 */
public class LegacyPublicVectorStore implements VectorStore {

    private static final Logger log = LoggerFactory.getLogger(LegacyPublicVectorStore.class);

    private final JdbcTemplate jdbcTemplate;
    private final boolean enabled;

    public LegacyPublicVectorStore(JdbcTemplate jdbcTemplate, boolean enabled) {
        this.jdbcTemplate = jdbcTemplate;
        this.enabled = enabled;
    }

    @Override
    public void add(List<Document> documents) {
        throw new UnsupportedOperationException("legacy vector store is delete-only");
    }

    @Override
    public void delete(List<String> ids) {
        if (!enabled) {
            throw new IllegalStateException("Vector index disabled");
        }
        if (ids == null || ids.isEmpty()) {
            return;
        }
        if (jdbcTemplate == null) {
            throw new IllegalStateException("Legacy vector store unavailable");
        }
        for (String id : ids) {
            if (id == null || id.isBlank()) {
                continue;
            }
            jdbcTemplate.update("DELETE FROM public.vector_store WHERE id = CAST(? AS uuid)", id.trim());
        }
        log.info("[VECTOR-INDEX] legacy public.vector_store rows deleted count={}", ids.size());
    }

    @Override
    public void delete(Filter.Expression expression) {
        throw new UnsupportedOperationException("legacy vector store is delete-only");
    }

    @Override
    public List<Document> similaritySearch(SearchRequest request) {
        return List.of();
    }
}
