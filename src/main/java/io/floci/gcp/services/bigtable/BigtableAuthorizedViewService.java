package io.floci.gcp.services.bigtable;

import com.google.bigtable.admin.v2.AuthorizedView;
import com.google.bigtable.admin.v2.ColumnFamily;
import com.google.bigtable.admin.v2.CreateAuthorizedViewMetadata;
import com.google.bigtable.admin.v2.CreateAuthorizedViewRequest;
import com.google.bigtable.admin.v2.DeleteAuthorizedViewRequest;
import com.google.bigtable.admin.v2.GetAuthorizedViewRequest;
import com.google.bigtable.admin.v2.ListAuthorizedViewsRequest;
import com.google.bigtable.admin.v2.ListAuthorizedViewsResponse;
import com.google.bigtable.admin.v2.UpdateAuthorizedViewMetadata;
import com.google.bigtable.admin.v2.UpdateAuthorizedViewRequest;
import com.google.longrunning.Operation;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Timestamp;
import com.google.protobuf.util.Timestamps;
import io.floci.gcp.services.bigtable.model.StoredTable;
import io.floci.gcp.services.iam.IamService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.locks.Lock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Authorized views of {@code google.bigtable.admin.v2.BigtableTableAdmin}. A table's views are stored with its
 * metadata, so they share its lifecycle: deleting the table deletes them, and every change to them holds the
 * table's write lock (see {@link BigtableTableService}).
 */
@ApplicationScoped
public class BigtableAuthorizedViewService {

    private static final Logger LOG = Logger.getLogger(BigtableAuthorizedViewService.class);

    private static final Pattern VIEW_NAME = Pattern.compile("(projects/[^/]+/instances/[^/]+/tables/[^/]+)"
            + "/authorizedViews/([^/]*)");
    private static final String SUBSET_VIEW = "subset_view";
    private static final String DELETION_PROTECTION = "deletion_protection";
    private static final int MAX_QUALIFIER_SUBSETS = 10;
    /** floci-gcp's own bound: Bigtable's message for 101 row prefixes listed 91 pairs, and more were not tried. */
    static final int MAX_LISTED_OVERLAPS = 100;

    private final BigtableTableService tables;
    private final BigtableLocks locks;
    private final IamService iamService;

    @Inject
    public BigtableAuthorizedViewService(BigtableTableService tables, BigtableLocks locks, IamService iamService) {
        this.tables = tables;
        this.locks = locks;
        this.iamService = iamService;
    }

    /** Creates the view and answers with a completed operation, so clients never poll. */
    public Operation createAuthorizedView(CreateAuthorizedViewRequest request) {
        Timestamp start = now();
        String table = BigtableTableService.requireTableName(request.getParent());
        String id = request.getAuthorizedViewId();
        checkViewId(id);
        if (!request.hasAuthorizedView() || !request.getAuthorizedView().hasSubsetView()) {
            throw BigtableErrors.invalidArgument("authorized_view with a subset_view is required");
        }
        checkSubset(request.getAuthorizedView().getSubsetView());
        String name = table + "/authorizedViews/" + id;
        AuthorizedView view = AuthorizedView.newBuilder()
                .setName(name)
                .setSubsetView(request.getAuthorizedView().getSubsetView())
                .setDeletionProtection(request.getAuthorizedView().getDeletionProtection())
                .setEtag(newEtag())
                .build();
        Lock lock = locks.table(table).writeLock();
        lock.lock();
        try {
            StoredTable stored = requireTable(table, table);
            if (stored.authorizedViews().containsKey(id)) {
                throw BigtableErrors.authorizedViewAlreadyExists(name);
            }
            checkFamiliesExist(stored, view.getSubsetView());
            // A policy left by an earlier view of this name must not apply to the new one; its removal is durable
            // before the view is published.
            Map<String, byte[]> views = new TreeMap<>(stored.authorizedViews());
            views.put(id, view.toByteArray());
            iamService.createResourceAndPolicy(name, null, removeOldPolicy -> {
                removeOldPolicy.run();
                tables.storeTable(stored.withAuthorizedViews(views));
                return view;
            });
            LOG.infof("createAuthorizedView name=%s", name);
        } finally {
            lock.unlock();
        }
        return Operation.newBuilder()
                .setName("operations/" + name + "/operations/" + UUID.randomUUID())
                .setMetadata(BigtableTableService.pack(CreateAuthorizedViewMetadata.getDescriptor(),
                        CreateAuthorizedViewMetadata.newBuilder().setOriginalRequest(request)
                                .setRequestTime(start).setFinishTime(now()).build()))
                .setDone(true)
                .setResponse(BigtableTableService.pack(AuthorizedView.getDescriptor(), view))
                .build();
    }

    /**
     * Without a view, the whole view: the official Java client reads the subset view back without asking for
     * FULL, although the proto documents BASIC as the default.
     */
    public AuthorizedView getAuthorizedView(GetAuthorizedViewRequest request) {
        return render(requireView(requireViewName(request.getName())),
                request.getView() == AuthorizedView.ResponseView.RESPONSE_VIEW_UNSPECIFIED
                        ? AuthorizedView.ResponseView.FULL : request.getView());
    }

    /** Sorted by name, paged like ListTables. */
    public ListAuthorizedViewsResponse listAuthorizedViews(ListAuthorizedViewsRequest request) {
        String table = BigtableTableService.requireTableName(request.getParent());
        if (request.getPageSize() < 0) {
            throw BigtableErrors.invalidArgument("page_size must not be negative");
        }
        AuthorizedView.ResponseView view = request.getView() == AuthorizedView.ResponseView.RESPONSE_VIEW_UNSPECIFIED
                ? AuthorizedView.ResponseView.NAME_ONLY : request.getView();
        int pageSize = request.getPageSize();
        String after = null;
        if (!request.getPageToken().isEmpty()) {
            BigtableTableService.PageCursor cursor = BigtableTableService.PageCursor.decode(request.getPageToken(),
                    table + "/authorizedViews/");
            if (pageSize != 0 && pageSize != cursor.pageSize()) {
                throw BigtableErrors.invalidArgument("page_size must match the first request's page_size");
            }
            pageSize = cursor.pageSize();
            after = cursor.lastName();
        }
        List<AuthorizedView> views = new ArrayList<>();
        for (byte[] stored : requireTable(table, table).authorizedViews().values()) {
            AuthorizedView parsed = parse(stored);
            if (after == null || parsed.getName().compareTo(after) > 0) {
                views.add(parsed);
            }
        }
        ListAuthorizedViewsResponse.Builder response = ListAuthorizedViewsResponse.newBuilder();
        int count = pageSize == 0 ? views.size() : Math.min(pageSize, views.size());
        for (int i = 0; i < count; i++) {
            response.addAuthorizedViews(render(views.get(i), view));
        }
        if (count < views.size()) {
            response.setNextPageToken(new BigtableTableService.PageCursor(views.get(count - 1).getName(), pageSize)
                    .encode());
        }
        return response.build();
    }

    /**
     * Updates the fields the mask names; an empty mask updates the fields the request sets, {@code *} every field.
     * A request etag must match the view's. Answers with a completed operation.
     */
    public Operation updateAuthorizedView(UpdateAuthorizedViewRequest request) {
        Timestamp start = now();
        AuthorizedView requested = request.getAuthorizedView();
        String name = requireViewName(requested.getName());
        List<String> paths = request.getUpdateMask().getPathsList();
        boolean subsetView;
        boolean deletionProtection;
        if (paths.isEmpty()) {
            subsetView = requested.hasSubsetView();
            deletionProtection = requested.getDeletionProtection();
        } else {
            subsetView = false;
            deletionProtection = false;
            for (String path : paths) {
                switch (path) {
                    case SUBSET_VIEW -> subsetView = true;
                    case DELETION_PROTECTION -> deletionProtection = true;
                    case "*" -> {
                        subsetView = true;
                        deletionProtection = true;
                    }
                    default -> throw BigtableErrors.invalidArgument("Unsupported update_mask path \"" + path + "\"");
                }
            }
        }
        Matcher matcher = VIEW_NAME.matcher(name);
        if (!matcher.matches()) {
            throw new IllegalStateException("Unchecked view name " + name);
        }
        String table = matcher.group(1);
        String id = matcher.group(2);
        if (subsetView) {
            checkSubset(requested.getSubsetView());
        }
        AuthorizedView updated;
        Lock lock = locks.table(table).writeLock();
        lock.lock();
        try {
            StoredTable stored = requireTable(table, name);
            AuthorizedView current = view(stored, name, id);
            checkEtag(current, requested.getEtag());
            AuthorizedView.Builder next = current.toBuilder();
            if (subsetView) {
                checkFamiliesExist(stored, requested.getSubsetView());
                if (!request.getIgnoreWarnings() && !covers(requested.getSubsetView(), current.getSubsetView())) {
                    throw BigtableErrors.failedPrecondition("The updated Authorized View " + name + " may be more"
                            + " restrictive than before. Operations on this Authorized View may silently return less"
                            + " data, which can impact reads and conditional mutations. If you understand this risk"
                            + " and would still like to proceed with the update, please send another request with"
                            + " ignore_warnings = true.");
                }
                next.setSubsetView(requested.getSubsetView());
            }
            if (deletionProtection) {
                next.setDeletionProtection(requested.getDeletionProtection());
            }
            updated = next.setEtag(newEtag()).build();
            Map<String, byte[]> views = new TreeMap<>(stored.authorizedViews());
            views.put(id, updated.toByteArray());
            tables.storeTable(stored.withAuthorizedViews(views));
            LOG.infof("updateAuthorizedView name=%s paths=%s", name, paths);
        } finally {
            lock.unlock();
        }
        return Operation.newBuilder()
                .setName("operations/" + name + "/operations/" + UUID.randomUUID())
                .setMetadata(BigtableTableService.pack(UpdateAuthorizedViewMetadata.getDescriptor(),
                        UpdateAuthorizedViewMetadata.newBuilder().setOriginalRequest(request)
                                .setRequestTime(start).setFinishTime(now()).build()))
                .setDone(true)
                .setResponse(BigtableTableService.pack(AuthorizedView.getDescriptor(), updated))
                .build();
    }

    public void deleteAuthorizedView(DeleteAuthorizedViewRequest request) {
        String name = requireViewName(request.getName());
        Matcher matcher = VIEW_NAME.matcher(name);
        if (!matcher.matches()) {
            throw new IllegalStateException("Unchecked view name " + name);
        }
        String table = matcher.group(1);
        String id = matcher.group(2);
        Lock lock = locks.table(table).writeLock();
        lock.lock();
        try {
            StoredTable stored = requireTable(table, name);
            AuthorizedView current = view(stored, name, id);
            checkEtag(current, request.getEtag());
            if (current.getDeletionProtection()) {
                throw BigtableErrors.authorizedViewProtected(name);
            }
            Map<String, byte[]> views = new TreeMap<>(stored.authorizedViews());
            views.remove(id);
            // As for a deleted table, the view is gone from its file before its policy is removed, so a crash in
            // between cannot bring the view back without its bindings.
            iamService.deleteResourceAndPolicy(name,
                    () -> tables.storeTableDurably(stored.withAuthorizedViews(views)));
            LOG.infof("deleteAuthorizedView name=%s", name);
        } finally {
            lock.unlock();
        }
    }

    /** The view a data request names, checked against the table it reads. */
    static BigtableAuthorizedView dataView(StoredTable table, String viewName) {
        Matcher matcher = VIEW_NAME.matcher(viewName);
        if (!matcher.matches() || !matcher.group(1).equals(table.name())) {
            throw new IllegalStateException("View " + viewName + " is not a view of " + table.name());
        }
        byte[] stored = table.authorizedViews().get(matcher.group(2));
        if (stored == null) {
            throw BigtableErrors.authorizedViewNotFound(viewName);
        }
        return BigtableAuthorizedView.of(parse(stored));
    }

    /** The view an admin request names; a missing view and a view of a missing table fail alike. */
    AuthorizedView requireView(String name) {
        return requireView(tables, name);
    }

    /** The view an admin or policy request names; a missing view and a view of a missing table fail alike. */
    static AuthorizedView requireView(BigtableTableService tables, String name) {
        Matcher matcher = VIEW_NAME.matcher(name);
        if (!matcher.matches()) {
            throw BigtableErrors.failedToRead(name);
        }
        StoredTable stored = tables.findTable(matcher.group(1));
        if (stored == null) {
            throw BigtableErrors.failedToRead(name);
        }
        return view(stored, name, matcher.group(2));
    }

    /** The table of a view admin request; Bigtable answers a missing one as {@code name} failing to read. */
    private StoredTable requireTable(String table, String name) {
        StoredTable stored = tables.findTable(table);
        if (stored == null) {
            throw BigtableErrors.failedToRead(name);
        }
        return stored;
    }

    /** Bigtable rejects a view naming a family the table lacks, with {@code ignore_warnings} too. */
    private static void checkFamiliesExist(StoredTable stored, AuthorizedView.SubsetView subset) {
        Map<String, ColumnFamily> families = BigtableTableService.schemaOf(stored).getColumnFamiliesMap();
        for (String family : new TreeSet<>(subset.getFamilySubsetsMap().keySet())) {
            if (!families.containsKey(family)) {
                throw BigtableErrors.invalidArgument("Column family doesn't exist: " + family);
            }
        }
    }

    /** The table of a valid view name. */
    static String tableOf(String viewName) {
        Matcher matcher = VIEW_NAME.matcher(requireViewName(viewName));
        if (!matcher.matches()) {
            throw new IllegalStateException("Unchecked view name " + viewName);
        }
        return matcher.group(1);
    }

    static String requireViewName(String name) {
        Matcher matcher = VIEW_NAME.matcher(name);
        if (!matcher.matches()) {
            throw BigtableErrors.invalidArgument("Invalid authorized view name \"" + name + "\": expected "
                    + "projects/{project}/instances/{instance}/tables/{table}/authorizedViews/{authorized_view}");
        }
        BigtableTableService.requireTableName(matcher.group(1));
        checkViewId(matcher.group(2));
        return name;
    }

    static AuthorizedView parse(byte[] stored) {
        try {
            return AuthorizedView.parseFrom(stored);
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException("Stored Bigtable authorized view is not a valid AuthorizedView", e);
        }
    }

    private static AuthorizedView view(StoredTable table, String name, String id) {
        byte[] stored = table.authorizedViews().get(id);
        if (stored == null) {
            throw BigtableErrors.failedToRead(name);
        }
        return parse(stored);
    }

    private static AuthorizedView render(AuthorizedView view, AuthorizedView.ResponseView responseView) {
        return switch (responseView) {
            case NAME_ONLY -> AuthorizedView.newBuilder().setName(view.getName()).build();
            case BASIC -> view.toBuilder().clearSubsetView().build();
            case FULL -> view;
            case RESPONSE_VIEW_UNSPECIFIED, UNRECOGNIZED ->
                    throw BigtableErrors.invalidArgument("Unsupported view " + responseView);
        };
    }

    /**
     * Bigtable's limits on a subset view: at most 10 qualifiers and qualifier prefixes in all, and no row prefix
     * that starts with another.
     */
    private static void checkSubset(AuthorizedView.SubsetView subset) {
        int qualifiers = 0;
        for (AuthorizedView.FamilySubsets family : subset.getFamilySubsetsMap().values()) {
            qualifiers += new HashSet<>(family.getQualifiersList()).size()
                    + new HashSet<>(family.getQualifierPrefixesList()).size();
        }
        if (qualifiers > MAX_QUALIFIER_SUBSETS) {
            throw BigtableErrors.invalidArgument("The resulting Authorized View is too complex. An Authorized View"
                    + " can reference, at most, " + MAX_QUALIFIER_SUBSETS + " distinct qualifiers or qualifier"
                    + " subsets.");
        }
        List<String> overlaps = overlaps(subset.getRowPrefixesList());
        if (!overlaps.isEmpty()) {
            throw BigtableErrors.invalidArgument("Overlapping row prefixes '" + String.join(", ", overlaps) + "'");
        }
    }

    /**
     * The first {@link #MAX_LISTED_OVERLAPS} pairs of a longer and a shorter row prefix it starts with, in the order
     * of the longer prefix. Nested prefixes make pairs in proportion to the square of their number, so the search
     * stops there.
     */
    private static List<String> overlaps(List<ByteString> rowPrefixes) {
        List<ByteString> prefixes = rowPrefixes.stream().distinct()
                .sorted(ByteString.unsignedLexicographicalComparator()).toList();
        List<String> overlaps = new ArrayList<>();
        // A prefix sorts before every key that starts with it, and so does every key in between: the earlier
        // prefixes of a key are the chain of earlier prefixes it still starts with.
        Deque<ByteString> chain = new ArrayDeque<>();
        for (ByteString prefix : prefixes) {
            while (!chain.isEmpty() && !prefix.startsWith(chain.peekLast())) {
                chain.removeLast();
            }
            for (ByteString shorter : chain) {
                overlaps.add("(" + prefix.toStringUtf8() + "," + shorter.toStringUtf8() + ")");
                if (overlaps.size() == MAX_LISTED_OVERLAPS) {
                    return overlaps;
                }
            }
            chain.addLast(prefix);
        }
        return overlaps;
    }

    /**
     * Whether {@code next} includes every row and column {@code current} does, so an update loses no data. Bigtable
     * asks for ignore_warnings otherwise. {@code next} has passed {@link #checkSubset}.
     */
    static boolean covers(AuthorizedView.SubsetView next, AuthorizedView.SubsetView current) {
        TreeSet<ByteString> rowPrefixes = new TreeSet<>(ByteString.unsignedLexicographicalComparator());
        rowPrefixes.addAll(next.getRowPrefixesList());
        for (ByteString row : current.getRowPrefixesList()) {
            // No prefix of next starts with another, so only the greatest one not after row can be a prefix of it.
            ByteString floor = rowPrefixes.floor(row);
            if (floor == null || !row.startsWith(floor)) {
                return false;
            }
        }
        for (Map.Entry<String, AuthorizedView.FamilySubsets> family : current.getFamilySubsetsMap().entrySet()) {
            AuthorizedView.FamilySubsets wider = next.getFamilySubsetsMap().get(family.getKey());
            if (wider == null) {
                return false;
            }
            for (ByteString qualifier : family.getValue().getQualifiersList()) {
                if (!wider.getQualifiersList().contains(qualifier)
                        && wider.getQualifierPrefixesList().stream().noneMatch(qualifier::startsWith)) {
                    return false;
                }
            }
            for (ByteString prefix : family.getValue().getQualifierPrefixesList()) {
                if (wider.getQualifierPrefixesList().stream().noneMatch(prefix::startsWith)) {
                    return false;
                }
            }
        }
        return true;
    }

    /** Authorized view IDs follow the table ID rules; the messages are Bigtable's. */
    private static void checkViewId(String id) {
        if (id.isEmpty() || id.length() > BigtableTableService.MAX_TABLE_ID_LENGTH) {
            throw BigtableErrors.invalidArgument("Invalid id for collection authorizedViews : Length should be"
                    + " between [1," + BigtableTableService.MAX_TABLE_ID_LENGTH + "], but found " + id.length()
                    + " '" + id + "'");
        }
        if (!BigtableTableService.TABLE_ID.matcher(id).matches()) {
            throw BigtableErrors.invalidArgument("Invalid id for collection authorizedViews : Should match "
                    + BigtableTableService.TABLE_ID.pattern() + " but found '" + id + "'");
        }
    }

    private static void checkEtag(AuthorizedView current, String etag) {
        if (!etag.isEmpty() && !etag.equals(current.getEtag())) {
            throw BigtableErrors.etagMismatch(current.getName());
        }
    }

    private static String newEtag() {
        return UUID.randomUUID().toString();
    }

    private static Timestamp now() {
        return Timestamps.fromMillis(Instant.now().toEpochMilli());
    }
}
