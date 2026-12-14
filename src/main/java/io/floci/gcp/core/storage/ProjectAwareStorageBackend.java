package io.floci.gcp.core.storage;

import io.floci.core.storage.ScopeSupplier;
import io.floci.core.storage.ScopedStorageBackend;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import io.floci.gcp.core.common.RequestContext;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.inject.Instance;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * floci-gcp's project store: a {@link ScopedStorageBackend} whose scope is the GCP project ID, so
 * every key is stored as {@code <project>/<key>} ({@link ProjectKeys}) and each project sees only
 * its own resources.
 *
 * <p>On the request path the project ID is read from {@link RequestContext},
 * populated by {@code ProjectContextFilter}. Outside a request (async workers,
 * startup) the {@code defaultProjectId} is used.
 */
public class ProjectAwareStorageBackend<V> extends ScopedStorageBackend<V> {

    public ProjectAwareStorageBackend(StorageBackend<String, V> delegate,
                                      Instance<RequestContext> requestContextInstance,
                                      String defaultProjectId) {
        super(delegate, ProjectKeys.INSTANCE,
                ScopeSupplier.orElse(() -> requestProject(requestContextInstance), defaultProjectId),
                defaultProjectId);
    }

    // --- Explicit-project methods for async workers ---

    /** A request-independent view for protocols whose project is carried in a message. */
    public StorageBackend<String, V> forProject(String projectId) {
        return in(projectId);
    }

    public Optional<V> getForProject(String projectId, String key) {
        return getIn(projectId, key);
    }

    public void putForProject(String projectId, String key, V value) {
        putIn(projectId, key, value);
    }

    public void deleteForProject(String projectId, String key) {
        deleteIn(projectId, key);
    }

    /** Prefixes both halves of the batch with the project and applies it to the delegate as one batch. */
    public void applyForProject(String projectId, StorageBatch<String, V> batch) {
        applyIn(projectId, batch);
    }

    public List<V> scanForProject(String projectId, Predicate<String> keyFilter) {
        return scanIn(projectId, keyFilter);
    }

    public Set<String> keysForProject(String projectId) {
        return keysIn(projectId);
    }

    /** Every project's entries by logical key; keys without a project are skipped. */
    public Map<String, V> scanAllProjectsAsMap() {
        Map<String, V> result = new LinkedHashMap<>();
        for (String rawKey : delegate().keys()) {
            int slash = rawKey.indexOf('/');
            if (slash < 0) continue;
            String logicalKey = rawKey.substring(slash + 1);
            delegate().get(rawKey).ifPresent(v -> result.put(logicalKey, v));
        }
        return result;
    }

    /** Every project's values whose logical key passes the filter; keys without a project are skipped. */
    public List<V> scanAllProjects(Predicate<String> keyFilter) {
        return scanEveryScope(keyFilter);
    }

    private static String requestProject(Instance<RequestContext> requestContextInstance) {
        if (requestContextInstance == null) {
            return null;
        }
        try {
            return requestContextInstance.get().getProjectId();
        } catch (ContextNotActiveException ignored) {
            return null;
        }
    }
}
