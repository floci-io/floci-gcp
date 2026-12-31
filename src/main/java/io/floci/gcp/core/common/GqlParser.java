package io.floci.gcp.core.common;

import com.google.datastore.v1.CompositeFilter;
import com.google.datastore.v1.Filter;
import com.google.datastore.v1.GqlQuery;
import com.google.datastore.v1.GqlQueryParameter;
import com.google.datastore.v1.Key;
import com.google.datastore.v1.KindExpression;
import com.google.datastore.v1.PartitionId;
import com.google.datastore.v1.PropertyFilter;
import com.google.datastore.v1.PropertyReference;
import com.google.datastore.v1.Query;
import com.google.datastore.v1.Value;
import com.google.protobuf.Int32Value;
import com.google.protobuf.NullValue;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Minimal GQL-to-StructuredQuery converter for Datastore.
 * Handles the subset of GQL used by typical SDK and console queries.
 */
public final class GqlParser {

    private static final Pattern FROM_PATTERN =
            Pattern.compile("(?i)\\bFROM\\s+`?(\\w+)`?");
    private static final Pattern LIMIT_PATTERN =
            Pattern.compile("(?i)\\bLIMIT\\s+(\\d+)");
    private static final Pattern OFFSET_PATTERN =
            Pattern.compile("(?i)\\bOFFSET\\s+(\\d+)");
    private static final Pattern WHERE_BLOCK =
            Pattern.compile("(?i)\\bWHERE\\s+(.+?)(?:\\s+(?:ORDER\\s+BY|LIMIT|OFFSET)|$)");
    private static final Pattern CONDITION_PATTERN = Pattern.compile(
            "(?i)^\\s*(`?\\w+`?)\\s*(\\bHAS\\s+ANCESTOR\\b|=|!=|<=|>=|<|>)\\s*"
                    + "(@\\w+|KEY\\s*\\(.*\\)|'(?:''|\\\\.|[^'\\\\])*'|\"(?:\"\"|\\\\.|[^\"\\\\])*\""
                    + "|true|false|null|-?\\d+(?:\\.\\d+)?)\\s*$");
    private static final Pattern HAS_ANCESTOR_KEYWORD =
            Pattern.compile("(?i)\\bHAS\\s+ANCESTOR\\b");
    private static final Pattern KEY_LITERAL_PATTERN =
            Pattern.compile("(?is)^KEY\\s*\\((.*)\\)$");
    private static final Pattern PARTITION_FN_PATTERN =
            Pattern.compile("(?is)^(PROJECT|DATASET|NAMESPACE)\\s*\\((.*)\\)$");
    private static final Pattern INTEGER_PATTERN =
            Pattern.compile("^-?\\d+$");

    private GqlParser() {}

    public static Query toStructuredQuery(GqlQuery gql) {
        return toStructuredQuery(gql, null);
    }

    public static Query toStructuredQuery(GqlQuery gql, PartitionId partitionId) {
        String qs = gql.getQueryString();
        Query.Builder query = Query.newBuilder();

        Matcher whereMatcher = WHERE_BLOCK.matcher(qs);
        boolean hasWhere = whereMatcher.find();
        String beforeWhere = hasWhere ? qs.substring(0, whereMatcher.start()) : qs;

        Matcher fromMatcher = FROM_PATTERN.matcher(beforeWhere);
        if (fromMatcher.find()) {
            query.addKind(KindExpression.newBuilder().setName(fromMatcher.group(1)).build());
        }

        Matcher limitMatcher = LIMIT_PATTERN.matcher(qs);
        if (limitMatcher.find()) {
            query.setLimit(Int32Value.of(Integer.parseInt(limitMatcher.group(1))));
        }

        Matcher offsetMatcher = OFFSET_PATTERN.matcher(qs);
        if (offsetMatcher.find()) {
            query.setOffset(Integer.parseInt(offsetMatcher.group(1)));
        }

        if (hasWhere) {
            String whereClause = whereMatcher.group(1).trim();
            Filter filter = parseWhereClause(whereClause, gql.getNamedBindingsMap(),
                    gql.getPositionalBindingsList(), partitionId);
            if (filter != null) {
                query.setFilter(filter);
            }
        }

        return query.build();
    }

    private static Filter parseWhereClause(String clause,
            Map<String, GqlQueryParameter> namedBindings,
            List<GqlQueryParameter> positionalBindings,
            PartitionId partitionId) {
        List<String> andParts = splitTopLevelAnd(clause);
        List<Filter> filters = new ArrayList<>();
        for (String part : andParts) {
            Filter f = parseSingleCondition(part.trim(), namedBindings, positionalBindings, partitionId);
            if (f != null) {
                filters.add(f);
            }
        }
        if (filters.isEmpty()) {
            return null;
        }
        if (filters.size() == 1) {
            return filters.get(0);
        }
        return Filter.newBuilder()
                .setCompositeFilter(CompositeFilter.newBuilder()
                        .setOp(CompositeFilter.Operator.AND)
                        .addAllFilters(filters)
                        .build())
                .build();
    }

    private static Filter parseSingleCondition(String cond,
            Map<String, GqlQueryParameter> namedBindings,
            List<GqlQueryParameter> positionalBindings,
            PartitionId partitionId) {
        Matcher m = CONDITION_PATTERN.matcher(cond);
        if (!m.matches()) {
            if (HAS_ANCESTOR_KEYWORD.matcher(cond).find()) {
                throw GcpException.invalidArgument("Invalid HAS ANCESTOR condition: " + cond);
            }
            return null;
        }
        String propName = m.group(1).replace("`", "");
        String op = m.group(2);
        String rawValue = m.group(3);

        PropertyFilter.Operator operator;
        if (op.toUpperCase(Locale.ROOT).startsWith("HAS")) {
            operator = PropertyFilter.Operator.HAS_ANCESTOR;
        } else {
            operator = switch (op) {
                case "=" -> PropertyFilter.Operator.EQUAL;
                case "!=" -> PropertyFilter.Operator.NOT_EQUAL;
                case "<" -> PropertyFilter.Operator.LESS_THAN;
                case "<=" -> PropertyFilter.Operator.LESS_THAN_OR_EQUAL;
                case ">" -> PropertyFilter.Operator.GREATER_THAN;
                case ">=" -> PropertyFilter.Operator.GREATER_THAN_OR_EQUAL;
                default -> PropertyFilter.Operator.EQUAL;
            };
        }

        Value value = resolveValue(rawValue, namedBindings, positionalBindings, partitionId);
        if (value == null) {
            if (operator == PropertyFilter.Operator.HAS_ANCESTOR) {
                throw GcpException.invalidArgument("Unbound GQL parameter: " + rawValue);
            }
            return null;
        }

        return Filter.newBuilder()
                .setPropertyFilter(PropertyFilter.newBuilder()
                        .setProperty(PropertyReference.newBuilder().setName(propName).build())
                        .setOp(operator)
                        .setValue(value)
                        .build())
                .build();
    }

    private static Value resolveValue(String raw,
            Map<String, GqlQueryParameter> namedBindings,
            List<GqlQueryParameter> positionalBindings,
            PartitionId partitionId) {
        if (raw.startsWith("@")) {
            String paramName = raw.substring(1);
            if (namedBindings.containsKey(paramName)) {
                return namedBindings.get(paramName).getValue();
            }
            try {
                int idx = Integer.parseInt(paramName) - 1;
                if (idx >= 0 && idx < positionalBindings.size()) {
                    return positionalBindings.get(idx).getValue();
                }
            } catch (NumberFormatException ignored) {
                // Non-numeric @name that was not found in namedBindings.
            }
            return null;
        }
        Matcher keyMatcher = KEY_LITERAL_PATTERN.matcher(raw);
        if (keyMatcher.matches()) {
            return Value.newBuilder()
                    .setKeyValue(parseKeyLiteral(keyMatcher.group(1), partitionId))
                    .build();
        }
        if (isQuoted(raw)) {
            return Value.newBuilder()
                    .setStringValue(unquoteString(raw))
                    .build();
        }
        if ("true".equalsIgnoreCase(raw)) {
            return Value.newBuilder().setBooleanValue(true).build();
        }
        if ("false".equalsIgnoreCase(raw)) {
            return Value.newBuilder().setBooleanValue(false).build();
        }
        if ("null".equalsIgnoreCase(raw)) {
            return Value.newBuilder().setNullValue(NullValue.NULL_VALUE).build();
        }
        try {
            if (raw.contains(".")) {
                return Value.newBuilder().setDoubleValue(Double.parseDouble(raw)).build();
            }
            return Value.newBuilder().setIntegerValue(Long.parseLong(raw)).build();
        } catch (NumberFormatException e) {
            return Value.newBuilder().setStringValue(raw).build();
        }
    }

    private static Key parseKeyLiteral(String body, PartitionId defaultPartition) {
        List<String> args = splitTopLevelCommas(body);
        String projectId = defaultPartition != null ? defaultPartition.getProjectId() : "";
        String namespaceId = defaultPartition != null ? defaultPartition.getNamespaceId() : "";

        int index = 0;
        while (index < args.size()) {
            Matcher fnMatcher = PARTITION_FN_PATTERN.matcher(args.get(index));
            if (!fnMatcher.matches()) {
                break;
            }
            String fnName = fnMatcher.group(1).toUpperCase(Locale.ROOT);
            String fnArg = fnMatcher.group(2).trim();
            if (!isQuoted(fnArg)) {
                throw GcpException.invalidArgument("Expected quoted string in " + fnName + "(...)");
            }
            String parsedValue = unquoteString(fnArg);
            if ("NAMESPACE".equals(fnName)) {
                namespaceId = parsedValue;
            } else {
                projectId = parsedValue;
            }
            index++;
        }

        int pathArgCount = args.size() - index;
        if (pathArgCount == 0 || pathArgCount % 2 != 0) {
            throw GcpException.invalidArgument("Invalid KEY literal path");
        }

        Key.Builder key = Key.newBuilder();
        if (!projectId.isEmpty() || !namespaceId.isEmpty()) {
            key.setPartitionId(PartitionId.newBuilder()
                    .setProjectId(projectId)
                    .setNamespaceId(namespaceId)
                    .build());
        }

        for (int i = index; i < args.size(); i += 2) {
            String kind = parseKindToken(args.get(i));
            String idToken = args.get(i + 1);
            Key.PathElement.Builder element = Key.PathElement.newBuilder().setKind(kind);
            if (isQuoted(idToken)) {
                element.setName(unquoteString(idToken));
            } else if (INTEGER_PATTERN.matcher(idToken).matches()) {
                long id;
                try {
                    id = Long.parseLong(idToken);
                } catch (NumberFormatException e) {
                    throw GcpException.invalidArgument("Invalid KEY literal ID: " + idToken);
                }
                if (id <= 0) {
                    throw GcpException.invalidArgument("KEY literal ID must be positive: " + idToken);
                }
                element.setId(id);
            } else {
                throw GcpException.invalidArgument("Invalid KEY literal identifier: " + idToken);
            }
            key.addPath(element.build());
        }
        return key.build();
    }

    private static String parseKindToken(String token) {
        String kind;
        if (isQuoted(token)) {
            kind = unquoteString(token);
        } else if (token.length() >= 2 && token.startsWith("`") && token.endsWith("`")) {
            kind = token.substring(1, token.length() - 1);
        } else {
            kind = token;
        }
        if (kind.isEmpty()) {
            throw GcpException.invalidArgument("KEY literal kind must not be empty");
        }
        return kind;
    }

    private static List<String> splitTopLevelAnd(String clause) {
        List<String> parts = new ArrayList<>();
        int start = 0;
        int depth = 0;
        char quote = 0;
        int len = clause.length();
        for (int i = 0; i < len; i++) {
            char c = clause.charAt(i);
            if (quote != 0) {
                if (c == '\\' && i + 1 < len) {
                    i++;
                } else if (c == quote) {
                    if (i + 1 < len && clause.charAt(i + 1) == quote) {
                        i++;
                    } else {
                        quote = 0;
                    }
                }
                continue;
            }
            if (c == '\'' || c == '"' || c == '`') {
                quote = c;
            } else if (c == '(') {
                depth++;
            } else if (c == ')' && depth > 0) {
                depth--;
            } else if (depth == 0 && matchesWordAt(clause, i, "AND")) {
                parts.add(clause.substring(start, i));
                i += 2;
                start = i + 1;
            }
        }
        parts.add(clause.substring(start));
        return parts;
    }

    private static boolean matchesWordAt(String text, int index, String word) {
        int end = index + word.length();
        if (end > text.length()) {
            return false;
        }
        if (!text.regionMatches(true, index, word, 0, word.length())) {
            return false;
        }
        boolean beforeOk = index == 0 || !isWordChar(text.charAt(index - 1));
        boolean afterOk = end == text.length() || !isWordChar(text.charAt(end));
        return beforeOk && afterOk;
    }

    private static boolean isWordChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    private static List<String> splitTopLevelCommas(String text) {
        String trimmed = text.trim();
        if (trimmed.isEmpty()) {
            return List.of();
        }
        List<String> items = new ArrayList<>();
        int start = 0;
        int depth = 0;
        char quote = 0;
        int len = trimmed.length();
        for (int i = 0; i < len; i++) {
            char c = trimmed.charAt(i);
            if (quote != 0) {
                if (c == '\\' && i + 1 < len) {
                    i++;
                } else if (c == quote) {
                    if (i + 1 < len && trimmed.charAt(i + 1) == quote) {
                        i++;
                    } else {
                        quote = 0;
                    }
                }
                continue;
            }
            if (c == '\'' || c == '"' || c == '`') {
                quote = c;
            } else if (c == '(') {
                depth++;
            } else if (c == ')') {
                if (depth == 0) {
                    throw GcpException.invalidArgument("Unbalanced parentheses in KEY literal");
                }
                depth--;
            } else if (c == ',' && depth == 0) {
                items.add(trimmed.substring(start, i).trim());
                start = i + 1;
            }
        }
        if (quote != 0 || depth != 0) {
            throw GcpException.invalidArgument("Unterminated string or parentheses in KEY literal");
        }
        items.add(trimmed.substring(start).trim());
        return items;
    }

    private static boolean isQuoted(String token) {
        return token.length() >= 2
                && ((token.startsWith("'") && token.endsWith("'"))
                || (token.startsWith("\"") && token.endsWith("\"")));
    }

    private static String unquoteString(String token) {
        char quote = token.charAt(0);
        String inner = token.substring(1, token.length() - 1);
        StringBuilder out = new StringBuilder(inner.length());
        for (int i = 0; i < inner.length(); i++) {
            char c = inner.charAt(i);
            if (c == '\\' && i + 1 < inner.length()) {
                out.append(inner.charAt(++i));
            } else if (c == quote && i + 1 < inner.length() && inner.charAt(i + 1) == quote) {
                out.append(quote);
                i++;
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }
}
