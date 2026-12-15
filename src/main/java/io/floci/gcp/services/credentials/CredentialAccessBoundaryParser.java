package io.floci.gcp.services.credentials;

import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.JsonNodes;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@ApplicationScoped
public class CredentialAccessBoundaryParser {

	static final String LEGACY_OBJECT_READER = "inRole:roles/storage.legacyObjectReader";
	static final String OBJECT_VIEWER = "inRole:roles/storage.objectViewer";
	static final String LEGACY_BUCKET_WRITER = "inRole:roles/storage.legacyBucketWriter";
	static final String OBJECT_USER = "inRole:roles/storage.objectUser";

	private static final Set<String> SUPPORTED_PERMISSIONS = Set.of(
			LEGACY_OBJECT_READER,
			OBJECT_VIEWER,
			LEGACY_BUCKET_WRITER,
			OBJECT_USER);
	/**
	 * The bucket's resource collections a {@code resource.name} prefix may name. GCS evaluates objects as
	 * {@code objects/} and hierarchical-namespace folders as {@code folders/}; floci-gcp has no folders, so
	 * a {@code folders/} prefix is accepted but never holds.
	 */
	private static final List<String> RESOURCE_COLLECTIONS = List.of("objects", "folders");
	private static final Pattern RESOURCE_PATTERN =
			Pattern.compile("^//storage\\.googleapis\\.com/projects/_/buckets/([^/]+)$");
	private static final Pattern RESOURCE_NAME_PREFIX_PATTERN =
			Pattern.compile("^resource\\.name\\.startsWith\\((.+)\\)$");
	private static final Pattern LIST_PREFIX_PATTERN =
			Pattern.compile("^api\\.getAttribute\\((.+),\\s*(.+)\\)\\.startsWith\\((.+)\\)$");

	private final ObjectMapper objectMapper;

	@Inject
	public CredentialAccessBoundaryParser(ObjectMapper objectMapper) {
		this.objectMapper = objectMapper;
	}

	public List<CredentialAccessBoundaryRule> parse(String options) {
		if (options == null || options.isBlank()) {
			throw invalidGrant("options is required");
		}

		JsonNode root;
		try {
			root = objectMapper.readTree(options);
		} catch (JacksonException e) {
			throw invalidGrant("options must be valid Credential Access Boundary JSON");
		}

		JsonNode rulesNode = root.path("accessBoundary").path("accessBoundaryRules");
		if (!rulesNode.isArray() || rulesNode.isEmpty()) {
			throw invalidGrant("accessBoundaryRules is required");
		}

		List<CredentialAccessBoundaryRule> rules = new ArrayList<>();
		for (JsonNode ruleNode : rulesNode) {
			String bucket = parseBucket(requiredText(ruleNode, "availableResource"));
			List<String> permissions = parsePermissions(ruleNode.path("availablePermissions"));
			JsonNode conditionNode = ruleNode.get("availabilityCondition");
			if (conditionNode == null || conditionNode.isNull()) {
				rules.add(new CredentialAccessBoundaryRule(bucket, permissions));
				continue;
			}
			String expression = JsonNodes.text(conditionNode.path("expression"), null);
			if (expression == null || expression.isBlank()) {
				throw invalidGrant("availabilityCondition.expression is required");
			}
			rules.add(new CredentialAccessBoundaryRule(bucket, permissions, parseConditions(bucket, expression)));
		}
		return rules;
	}

	private static String requiredText(JsonNode node, String field) {
		JsonNode value = node.get(field);
		if (value == null || !value.isString() || JsonNodes.text(value).isBlank()) {
			throw invalidGrant(field + " is required");
		}
		return JsonNodes.text(value);
	}

	private static String parseBucket(String availableResource) {
		Matcher matcher = RESOURCE_PATTERN.matcher(availableResource);
		if (!matcher.matches() || matcher.group(1).isBlank()) {
			throw invalidGrant("unsupported availableResource");
		}
		return matcher.group(1);
	}

	private static List<String> parsePermissions(JsonNode permissionsNode) {
		if (!permissionsNode.isArray() || permissionsNode.isEmpty()) {
			throw invalidGrant("availablePermissions is required");
		}
		List<String> permissions = new ArrayList<>();
		for (JsonNode permissionNode : permissionsNode) {
			if (!permissionNode.isString()) {
				throw invalidGrant("availablePermissions entries must be strings");
			}
			String permission = JsonNodes.text(permissionNode);
			if (!SUPPORTED_PERMISSIONS.contains(permission)) {
				throw invalidGrant("unsupported availablePermission");
			}
			permissions.add(permission);
		}
		return permissions;
	}

	private static List<CredentialAccessBoundaryCondition> parseConditions(String bucket, String expression) {
		Set<CredentialAccessBoundaryCondition> conditions = new LinkedHashSet<>();
		for (String part : splitOrExpression(expression)) {
			conditions.add(parseSingleExpression(bucket, part.trim()));
		}
		return new ArrayList<>(conditions);
	}

	private static List<String> splitOrExpression(String expression) {
		List<String> parts = new ArrayList<>();
		int start = 0;
		Character quote = null;
		boolean escaped = false;
		for (int i = 0; i < expression.length(); i++) {
			char ch = expression.charAt(i);
			if (escaped) {
				escaped = false;
				continue;
			}
			if (quote != null) {
				if (ch == '\\') {
					escaped = true;
				} else if (ch == quote) {
					quote = null;
				}
				continue;
			}
			if (ch == '\'' || ch == '"') {
				quote = ch;
			} else if (ch == '|' && i + 1 < expression.length() && expression.charAt(i + 1) == '|') {
				parts.add(expression.substring(start, i));
				start = i + 2;
				i++;
			}
		}
		if (quote != null) {
			throw invalidGrant("unterminated string literal in expression");
		}
		parts.add(expression.substring(start));
		return parts;
	}

	private static CredentialAccessBoundaryCondition parseSingleExpression(String bucket, String expression) {
		Matcher resourceMatcher = RESOURCE_NAME_PREFIX_PATTERN.matcher(expression);
		if (resourceMatcher.matches()) {
			String resourcePrefix = parseOnlyStringArgument(resourceMatcher.group(1));
			if (!namesBucketCollection(bucket, resourcePrefix)) {
				throw invalidGrant("resource.name prefix does not match availableResource bucket");
			}
			return CredentialAccessBoundaryCondition.resourceName(resourcePrefix);
		}

		Matcher listMatcher = LIST_PREFIX_PATTERN.matcher(expression);
		if (listMatcher.matches()) {
			String attribute = parseOnlyStringArgument(listMatcher.group(1));
			String defaultValue = parseOnlyStringArgument(listMatcher.group(2));
			String objectPrefix = parseOnlyStringArgument(listMatcher.group(3));
			if (!"storage.googleapis.com/objectListPrefix".equals(attribute) || !defaultValue.isEmpty()) {
				throw invalidGrant("unsupported api.getAttribute expression");
			}
			return CredentialAccessBoundaryCondition.listPrefix(objectPrefix);
		}

		throw invalidGrant("unsupported availabilityCondition expression");
	}

	private static boolean namesBucketCollection(String bucket, String resourcePrefix) {
		return RESOURCE_COLLECTIONS.stream()
				.map(collection -> CredentialAccessBoundaryRule.bucketResourceName(bucket) + "/" + collection + "/")
				.anyMatch(start -> resourcePrefix.startsWith(start) || start.startsWith(resourcePrefix));
	}

	private static String parseOnlyStringArgument(String argument) {
		String trimmed = argument.trim();
		if (trimmed.length() < 2) {
			throw invalidGrant("expected string literal");
		}
		char quote = trimmed.charAt(0);
		if ((quote != '\'' && quote != '"') || trimmed.charAt(trimmed.length() - 1) != quote) {
			throw invalidGrant("expected string literal");
		}
		return decodeCelString(trimmed.substring(1, trimmed.length() - 1), quote);
	}

	private static String decodeCelString(String value, char quote) {
		StringBuilder decoded = new StringBuilder(value.length());
		boolean escaped = false;
		for (int i = 0; i < value.length(); i++) {
			char ch = value.charAt(i);
			if (!escaped) {
				if (ch == '\\') {
					escaped = true;
				} else if (ch == quote) {
					throw invalidGrant("expected string literal");
				} else {
					decoded.append(ch);
				}
				continue;
			}
			switch (ch) {
				case '\\' -> decoded.append('\\');
				case '\'' -> decoded.append('\'');
				case '"' -> decoded.append('"');
				case 'n' -> decoded.append('\n');
				case 'r' -> decoded.append('\r');
				case 't' -> decoded.append('\t');
				case 'b' -> decoded.append('\b');
				case 'f' -> decoded.append('\f');
				default -> throw invalidGrant("unsupported string escape");
			}
			escaped = false;
		}
		if (escaped) {
			throw invalidGrant("unterminated string escape");
		}
		return decoded.toString();
	}

	private static GcpException invalidGrant(String message) {
		return GcpException.invalidArgument(message).withReason("invalid_grant");
	}
}
