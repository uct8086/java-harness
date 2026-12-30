package uct8086.ai.vector;

import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;

import java.util.List;

/**
 * Optional extension implemented by vector stores that can push metadata/tenant filters
 * into SQL. Calls remain compatible with the plain {@code VectorStore} interface.
 */
public interface FilteredVectorStore {

    /**
     * Similarity search with server-side filters. Implementations must fail open
     * (return an empty list and record logs/metrics) when the store is unavailable.
     */
    List<Document> similaritySearch(SearchRequest request, VectorQueryFilter filter);
}
