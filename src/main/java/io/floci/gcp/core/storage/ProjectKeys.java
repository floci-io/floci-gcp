package io.floci.gcp.core.storage;

import io.floci.core.storage.ScopeKeyCodec;

import java.util.Optional;

/**
 * floci-gcp's project-scoped storage keys: {@code <project>/<key>}. A stored key belongs to the
 * project before its first slash; a key without a slash belongs to no project, and reads across
 * every project skip it. floci-gcp scoped its keys from the start, so there are no legacy keys
 * to move.
 */
final class ProjectKeys implements ScopeKeyCodec {

    static final ProjectKeys INSTANCE = new ProjectKeys();

    private ProjectKeys() {
    }

    @Override
    public String prefix(String project) {
        return project + "/";
    }

    @Override
    public Optional<String> scopeOf(String storedKey) {
        int slash = storedKey.indexOf('/');
        return slash < 0 ? Optional.empty() : Optional.of(storedKey.substring(0, slash));
    }
}
