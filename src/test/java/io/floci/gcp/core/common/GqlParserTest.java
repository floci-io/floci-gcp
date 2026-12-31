package io.floci.gcp.core.common;

import com.google.datastore.v1.GqlQuery;
import com.google.datastore.v1.PropertyOrder;
import com.google.datastore.v1.Query;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class GqlParserTest {

    @Test
    void clauseWordsInsideQuotesDoNotStartAClause() {
        Query query = parse("SELECT * FROM Task "
                + "WHERE title = 'sort ORDER BY name LIMIT 5' AND note = \"it's OFFSET 3\"");

        assertEquals(List.of("sort ORDER BY name LIMIT 5", "it's OFFSET 3"),
                query.getFilter().getCompositeFilter().getFiltersList().stream()
                        .map(filter -> filter.getPropertyFilter().getValue().getStringValue()).toList());
        assertEquals(0, query.getOrderCount());
        assertEquals(false, query.hasLimit());
        assertEquals(0, query.getOffset());
    }

    @Test
    void ordersTakeQuotedAndUnquotedNames() {
        Query query = parse("SELECT * FROM Task ORDER BY `limit` DESC, `my-prop`, $cost asc, address.zip LIMIT 2");

        assertEquals(List.of("limit DESCENDING", "my-prop ASCENDING", "$cost ASCENDING", "address.zip ASCENDING"),
                query.getOrderList().stream().map(GqlParserTest::describe).toList());
        assertEquals(2, query.getLimit().getValue());
    }

    private static String describe(PropertyOrder order) {
        return order.getProperty().getName() + " " + order.getDirection();
    }

    private static Query parse(String query) {
        return GqlParser.toStructuredQuery(GqlQuery.newBuilder().setQueryString(query).setAllowLiterals(true).build());
    }
}
