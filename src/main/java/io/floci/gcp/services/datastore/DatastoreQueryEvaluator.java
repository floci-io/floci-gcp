package io.floci.gcp.services.datastore;

import com.google.datastore.v1.CompositeFilter;
import com.google.datastore.v1.Filter;
import com.google.datastore.v1.Key;
import com.google.datastore.v1.PropertyFilter;
import com.google.datastore.v1.PropertyOrder;
import com.google.datastore.v1.PropertyReference;
import com.google.datastore.v1.Query;
import com.google.datastore.v1.Value;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.datastore.model.StoredEntity;
import io.floci.gcp.services.datastore.model.StoredProperty;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * Filters and sorts entities the way Datastore's indexes do. An index holds every value of an array on its own, and
 * nothing for a missing property or an embedded entity.
 *
 * @see <a href="https://docs.cloud.google.com/datastore/docs/concepts/queries">Datastore queries</a>
 */
final class DatastoreQueryEvaluator {

    private static final String KEY = "__key__";

    /** An array sorts by its first value in this order that meets the filter. */
    private record Sort(String property, Comparator<Value> order, Predicate<StoredProperty> filter) {}

    private record Row(StoredEntity entity, Key key, List<Value> sortValues) {}

    private DatastoreQueryEvaluator() {}

    /** The entities that match the query, in its order and then by key. Offset and limit are left to the caller. */
    static List<StoredEntity> filterAndSort(List<StoredEntity> entities, Query query) {
        Predicate<StoredEntity> matches = matcher(query.getFilter());
        List<Sort> sorts = sorts(query);
        return entities.stream()
                .filter(matches)
                .map(entity -> row(entity, sorts))
                .flatMap(Optional::stream)
                .sorted((left, right) -> compare(left, right, sorts))
                .map(Row::entity)
                .toList();
    }

    // ── Filter ─────────────────────────────────────────────────────────────────

    /** Inequality filters on one property must all hold for the same value of an array. */
    private static Predicate<StoredEntity> matcher(Filter filter) {
        Predicate<StoredEntity> matcher = entity -> true;
        Map<String, Predicate<StoredProperty>> inequalities = new HashMap<>();
        for (Filter part : conjuncts(filter).toList()) {
            if (part.hasCompositeFilter()) {
                List<Predicate<StoredEntity>> alternatives = part.getCompositeFilter().getFiltersList().stream()
                        .map(DatastoreQueryEvaluator::matcher)
                        .toList();
                matcher = matcher.and(entity -> alternatives.stream().anyMatch(option -> option.test(entity)));
            } else if (part.hasPropertyFilter()) {
                PropertyFilter propertyFilter = part.getPropertyFilter();
                String name = propertyFilter.getProperty().getName();
                Predicate<StoredProperty> test = valueTest(propertyFilter);
                if (isInequality(propertyFilter)) {
                    inequalities.merge(name, test, Predicate::and);
                } else {
                    matcher = matcher.and(entity -> {
                        StoredProperty property = property(entity, name);
                        return property != null && test.test(property);
                    });
                }
            }
        }
        for (Map.Entry<String, Predicate<StoredProperty>> inequality : inequalities.entrySet()) {
            matcher = matcher.and(entity ->
                    indexedValues(entity, inequality.getKey()).stream().anyMatch(inequality.getValue()));
        }
        return matcher;
    }

    /** The filters that must all hold, with nested ANDs flattened. */
    private static Stream<Filter> conjuncts(Filter filter) {
        CompositeFilter composite = filter.getCompositeFilter();
        return composite.getOp() == CompositeFilter.Operator.AND
                ? composite.getFiltersList().stream().flatMap(DatastoreQueryEvaluator::conjuncts)
                : Stream.of(filter);
    }

    private static Predicate<StoredProperty> valueTest(PropertyFilter filter) {
        Value expected = filter.getValue();
        // Some clients leave the project out of a key, so the key of an entity compares by its path.
        BiPredicate<StoredProperty, Value> equal = KEY.equals(filter.getProperty().getName())
                ? (value, key) -> compare(value, key) == 0 : StoredProperty::matchesEqual;
        return switch (filter.getOp()) {
            case LESS_THAN -> value -> compare(value, expected) < 0;
            case LESS_THAN_OR_EQUAL -> value -> compare(value, expected) <= 0;
            case GREATER_THAN -> value -> compare(value, expected) > 0;
            case GREATER_THAN_OR_EQUAL -> value -> compare(value, expected) >= 0;
            case EQUAL -> value -> equal.test(value, expected);
            case NOT_EQUAL -> value -> !equal.test(value, expected);
            case IN, NOT_IN -> {
                List<Value> options = expected.getArrayValue().getValuesList();
                if (options.isEmpty()) {
                    throw GcpException.invalidArgument(filter.getOp() + " requires a non-empty ArrayValue");
                }
                yield filter.getOp() == PropertyFilter.Operator.IN
                        ? value -> options.stream().anyMatch(option -> equal.test(value, option))
                        : value -> options.stream().noneMatch(option -> equal.test(value, option));
            }
            case HAS_ANCESTOR -> {
                if (!expected.hasKeyValue()) {
                    throw GcpException.invalidArgument("HAS_ANCESTOR requires a key value");
                }
                yield value -> hasAncestor(value.toProto().getKeyValue(), expected.getKeyValue());
            }
            case OPERATOR_UNSPECIFIED, UNRECOGNIZED ->
                    throw GcpException.invalidArgument("Unknown property filter operator");
        };
    }

    private static int compare(StoredProperty value, Value expected) {
        return DatastoreValueOrder.compare(value.toProto(), expected);
    }

    /** As in the Datastore API, a key counts as its own ancestor. */
    private static boolean hasAncestor(Key key, Key ancestor) {
        List<Key.PathElement> prefix = ancestor.getPathList();
        return prefix.size() <= key.getPathCount() && prefix.equals(key.getPathList().subList(0, prefix.size()));
    }

    private static boolean isInequality(PropertyFilter filter) {
        return switch (filter.getOp()) {
            case LESS_THAN, LESS_THAN_OR_EQUAL, GREATER_THAN, GREATER_THAN_OR_EQUAL, NOT_EQUAL, NOT_IN -> true;
            default -> false;
        };
    }

    // ── Order ──────────────────────────────────────────────────────────────────

    /**
     * The orders of the query, then the ones that its inequality filters imply, in the direction of the last: by
     * property name, and the key at the end.
     */
    private static List<Sort> sorts(Query query) {
        List<PropertyOrder> orders = new ArrayList<>(query.getOrderList());
        PropertyOrder.Direction direction = orders.isEmpty()
                ? PropertyOrder.Direction.ASCENDING : orders.getLast().getDirection();
        propertyFilters(query.getFilter())
                .filter(DatastoreQueryEvaluator::isInequality)
                .map(filter -> filter.getProperty().getName())
                .filter(name -> query.getOrderList().stream()
                        .noneMatch(order -> order.getProperty().getName().equals(name)))
                .distinct()
                .sorted(Comparator.<String, Boolean>comparing(KEY::equals).thenComparing(Comparator.naturalOrder()))
                .forEach(name -> orders.add(PropertyOrder.newBuilder()
                        .setProperty(PropertyReference.newBuilder().setName(name))
                        .setDirection(direction)
                        .build()));

        Comparator<Value> ascending = DatastoreValueOrder::compare;
        return orders.stream()
                .map(order -> new Sort(order.getProperty().getName(),
                        order.getDirection() == PropertyOrder.Direction.DESCENDING ? ascending.reversed() : ascending,
                        demandOn(order.getProperty().getName(), query.getFilter())))
                .toList();
    }

    private static Stream<PropertyFilter> propertyFilters(Filter filter) {
        return filter.hasPropertyFilter()
                ? Stream.of(filter.getPropertyFilter())
                : filter.getCompositeFilter().getFiltersList().stream()
                        .flatMap(DatastoreQueryEvaluator::propertyFilters);
    }

    /** What the filter demands of a value of this property. Filters on other properties demand nothing. */
    private static Predicate<StoredProperty> demandOn(String property, Filter filter) {
        if (filter.hasPropertyFilter()) {
            return filter.getPropertyFilter().getProperty().getName().equals(property)
                    ? valueTest(filter.getPropertyFilter()) : value -> true;
        }
        if (!filter.hasCompositeFilter()) {
            return value -> true;
        }
        CompositeFilter composite = filter.getCompositeFilter();
        Stream<Predicate<StoredProperty>> demands = composite.getFiltersList().stream()
                .map(part -> demandOn(property, part));
        return composite.getOp() == CompositeFilter.Operator.AND
                ? demands.reduce(value -> true, Predicate::and)
                : demands.reduce(value -> false, Predicate::or);
    }

    /** Empty when the entity has no value for one of the orders, which leaves it out of the results. */
    private static Optional<Row> row(StoredEntity entity, List<Sort> sorts) {
        List<Value> sortValues = new ArrayList<>(sorts.size());
        for (Sort sort : sorts) {
            List<StoredProperty> values = indexedValues(entity, sort.property());
            if (values.isEmpty()) {
                return Optional.empty();
            }
            sortValues.add(values.stream()
                    .filter(sort.filter())
                    .map(StoredProperty::toProto)
                    .min(sort.order())
                    .orElse(Value.getDefaultInstance()));
        }
        return Optional.of(new Row(entity, DatastoreService.rebuildKey(entity), sortValues));
    }

    private static int compare(Row left, Row right, List<Sort> sorts) {
        for (int i = 0; i < sorts.size(); i++) {
            int byValue = sorts.get(i).order().compare(left.sortValues().get(i), right.sortValues().get(i));
            if (byValue != 0) {
                return byValue;
            }
        }
        return DatastoreValueOrder.compareKeys(left.key(), right.key());
    }

    // ── Values ─────────────────────────────────────────────────────────────────

    private static StoredProperty property(StoredEntity entity, String name) {
        return KEY.equals(name)
                ? StoredProperty.fromProto(Value.newBuilder().setKeyValue(DatastoreService.rebuildKey(entity)).build())
                : DatastoreService.resolveProperty(entity.getProperties(), name);
    }

    private static List<StoredProperty> indexedValues(StoredEntity entity, String name) {
        StoredProperty property = property(entity, name);
        if (property == null || "entity".equals(property.getType())) {
            return List.of();
        }
        if (!"array".equals(property.getType())) {
            return List.of(property);
        }
        return property.getArrayValues().stream().filter(value -> !"entity".equals(value.getType())).toList();
    }
}
