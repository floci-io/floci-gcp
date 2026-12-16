package io.floci.gcp.services.credentials;

import io.floci.core.storage.StorageJson;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CredentialAccessBoundaryParserTest {

	private final CredentialAccessBoundaryParser parser = new CredentialAccessBoundaryParser(JacksonConfig.jsonMapper());

	@Test
	void parsesReadRuleWithLegacyObjectReader() {
		List<CredentialAccessBoundaryRule> rules = parser.parse(cab(
				"bucket",
				CredentialAccessBoundaryParser.LEGACY_OBJECT_READER,
				"resource.name.startsWith('projects/_/buckets/bucket/objects/data/')"));

		assertEquals(1, rules.size());
		assertEquals("bucket", rules.getFirst().getBucket());
		assertEquals(List.of(CredentialAccessBoundaryCondition.resourceName("projects/_/buckets/bucket/objects/data/")),
				rules.getFirst().getConditions());
		assertEquals(List.of(CredentialAccessBoundaryParser.LEGACY_OBJECT_READER),
				rules.getFirst().getAvailablePermissions());
	}

	@Test
	void parsesListRuleWithObjectViewer() {
		List<CredentialAccessBoundaryRule> rules = parser.parse(cab(
				"bucket",
				CredentialAccessBoundaryParser.OBJECT_VIEWER,
				"api.getAttribute('storage.googleapis.com/objectListPrefix', '').startsWith('data/')"));

		assertEquals(List.of(CredentialAccessBoundaryCondition.listPrefix("data/")), rules.getFirst().getConditions());
		assertEquals(List.of(CredentialAccessBoundaryParser.OBJECT_VIEWER),
				rules.getFirst().getAvailablePermissions());
	}

	@Test
	void parsesWriteRuleWithLegacyBucketWriter() {
		List<CredentialAccessBoundaryRule> rules = parser.parse(cab(
				"bucket",
				CredentialAccessBoundaryParser.LEGACY_BUCKET_WRITER,
				"resource.name.startsWith('projects/_/buckets/bucket/objects/out')"));

		assertEquals(List.of(CredentialAccessBoundaryCondition.resourceName("projects/_/buckets/bucket/objects/out")),
				rules.getFirst().getConditions());
	}

	@Test
	void keepsEachOrAlternativeWithItsAttribute() {
		List<CredentialAccessBoundaryRule> rules = parser.parse(cab(
				"bucket",
				CredentialAccessBoundaryParser.OBJECT_VIEWER,
				"resource.name.startsWith('projects/_/buckets/bucket/objects/data/')"
						+ " || api.getAttribute('storage.googleapis.com/objectListPrefix', '').startsWith('data/')"));

		assertEquals(List.of(
						CredentialAccessBoundaryCondition.resourceName("projects/_/buckets/bucket/objects/data/"),
						CredentialAccessBoundaryCondition.listPrefix("data/")),
				rules.getFirst().getConditions());
	}

	@Test
	void parsesOrAlternativesWithDifferentPrefixes() {
		List<CredentialAccessBoundaryRule> rules = parser.parse(cab(
				"bucket",
				CredentialAccessBoundaryParser.OBJECT_VIEWER,
				"resource.name.startsWith('projects/_/buckets/bucket/objects/data/')"
						+ " || api.getAttribute('storage.googleapis.com/objectListPrefix', '').startsWith('other/')"));

		assertEquals(List.of(
						CredentialAccessBoundaryCondition.resourceName("projects/_/buckets/bucket/objects/data/"),
						CredentialAccessBoundaryCondition.listPrefix("other/")),
				rules.getFirst().getConditions());
	}

	@Test
	void acceptsEmptyAndBucketLevelPrefixes() {
		List<CredentialAccessBoundaryRule> rules = parser.parse(cab(
				"bucket",
				CredentialAccessBoundaryParser.OBJECT_VIEWER,
				"resource.name.startsWith('')"
						+ " || resource.name.startsWith('projects/_/buckets/bucket')"
						+ " || resource.name.startsWith('projects/_/buckets/bucket/objects/')"
						+ " || api.getAttribute('storage.googleapis.com/objectListPrefix', '').startsWith('')"));

		assertEquals(List.of(
						CredentialAccessBoundaryCondition.resourceName(""),
						CredentialAccessBoundaryCondition.resourceName("projects/_/buckets/bucket"),
						CredentialAccessBoundaryCondition.resourceName("projects/_/buckets/bucket/objects/"),
						CredentialAccessBoundaryCondition.listPrefix("")),
				rules.getFirst().getConditions());
	}

	@Test
	void rejectsResourceNamePrefixOfAnotherBucket() {
		assertInvalidGrant(cab(
				"bucket",
				CredentialAccessBoundaryParser.LEGACY_OBJECT_READER,
				"resource.name.startsWith('projects/_/buckets/bucket-other/objects/data/')"));
	}

	@Test
	void parsesFolderBoundaryWithObjectUser() {
		List<CredentialAccessBoundaryRule> rules = parser.parse(cab(
				"bucket",
				CredentialAccessBoundaryParser.OBJECT_USER,
				"resource.name.startsWith('projects/_/buckets/bucket/objects/example-folder/')"
						+ " || resource.name.startsWith('projects/_/buckets/bucket/folders/example-folder/')"
						+ " || api.getAttribute('storage.googleapis.com/objectListPrefix', '').startsWith('example-folder/')"));

		assertEquals(List.of(
						CredentialAccessBoundaryCondition.resourceName("projects/_/buckets/bucket/objects/example-folder/"),
						CredentialAccessBoundaryCondition.resourceName("projects/_/buckets/bucket/folders/example-folder/"),
						CredentialAccessBoundaryCondition.listPrefix("example-folder/")),
				rules.getFirst().getConditions());
		assertEquals(List.of(CredentialAccessBoundaryParser.OBJECT_USER),
				rules.getFirst().getAvailablePermissions());
	}

	@Test
	void rejectsResourceNamePrefixOfAnUnknownCollection() {
		assertInvalidGrant(cab(
				"bucket",
				CredentialAccessBoundaryParser.LEGACY_OBJECT_READER,
				"resource.name.startsWith('projects/_/buckets/bucket/foobar/data/')"));
		assertInvalidGrant(cab(
				"bucket",
				CredentialAccessBoundaryParser.LEGACY_OBJECT_READER,
				"resource.name.startsWith('projects/_/buckets/bucket/object/data/')"));
	}

	@Test
	void rejectsFolderPrefixOfAnotherBucket() {
		assertInvalidGrant(cab(
				"bucket",
				CredentialAccessBoundaryParser.OBJECT_USER,
				"resource.name.startsWith('projects/_/buckets/bucket-other/folders/data/')"));
	}

	@Test
	void parsesBucketWideRuleWithoutAvailabilityCondition() {
		List<CredentialAccessBoundaryRule> rules = parser.parse(cabWithoutCondition(
				"bucket", CredentialAccessBoundaryParser.OBJECT_VIEWER));

		assertEquals("bucket", rules.getFirst().getBucket());
		assertNull(rules.getFirst().getConditions());
		assertEquals("", rules.getFirst().getObjectPrefix());
		assertEquals(List.of(CredentialAccessBoundaryParser.OBJECT_VIEWER),
				rules.getFirst().getAvailablePermissions());
	}

	@Test
	void keepsPrefixesWithoutAddingASeparator() {
		List<CredentialAccessBoundaryRule> rules = parser.parse(cab(
				"bucket",
				CredentialAccessBoundaryParser.LEGACY_OBJECT_READER,
				"resource.name.startsWith('projects/_/buckets/bucket/objects/data')"
						+ " || api.getAttribute('storage.googleapis.com/objectListPrefix', '').startsWith('data')"));

		assertEquals(List.of(
						CredentialAccessBoundaryCondition.resourceName("projects/_/buckets/bucket/objects/data"),
						CredentialAccessBoundaryCondition.listPrefix("data")),
				rules.getFirst().getConditions());
	}

	@Test
	void decodesEscapedStrings() {
		List<CredentialAccessBoundaryRule> rules = parser.parse(cab(
				"bucket",
				CredentialAccessBoundaryParser.LEGACY_OBJECT_READER,
				"resource.name.startsWith('projects/_/buckets/bucket/objects/dir\\\\quoted\\'/')"));

		assertEquals(List.of(CredentialAccessBoundaryCondition.resourceName(
						"projects/_/buckets/bucket/objects/dir\\quoted'/")),
				rules.getFirst().getConditions());
	}

	@Test
	void parsedRulesRoundTripThroughStoredFormats() {
		List<CredentialAccessBoundaryRule> rules = parser.parse(cab(
				"bucket",
				CredentialAccessBoundaryParser.OBJECT_VIEWER,
				"resource.name.startsWith('projects/_/buckets/bucket/objects/data/')"
						+ " || api.getAttribute('storage.googleapis.com/objectListPrefix', '').startsWith('data/')"));
		rules = List.of(rules.getFirst(), new CredentialAccessBoundaryRule("bucket",
				List.of(CredentialAccessBoundaryParser.OBJECT_VIEWER)));

		for (ObjectMapper mapper : List.of(StorageJson.mapper(), StorageJson.cborMapper())) {
			List<CredentialAccessBoundaryRule> read = mapper.readValue(mapper.writeValueAsBytes(rules),
					new TypeReference<List<CredentialAccessBoundaryRule>>() {});

			for (int i = 0; i < rules.size(); i++) {
				assertEquals(rules.get(i).getBucket(), read.get(i).getBucket());
				assertEquals(rules.get(i).getObjectPrefix(), read.get(i).getObjectPrefix());
				assertEquals(rules.get(i).getAvailablePermissions(), read.get(i).getAvailablePermissions());
				assertEquals(rules.get(i).getConditions(), read.get(i).getConditions());
			}
		}

		ObjectMapper json = StorageJson.mapper();
		assertEquals(json.readTree("""
						[{"bucket": "bucket",
						  "availablePermissions": ["inRole:roles/storage.objectViewer"],
						  "conditions": [
							{"kind": "RESOURCE_NAME", "prefix": "projects/_/buckets/bucket/objects/data/"},
							{"kind": "LIST_PREFIX", "prefix": "data/"}]},
						 {"bucket": "bucket", "objectPrefix": "",
						  "availablePermissions": ["inRole:roles/storage.objectViewer"]}]
						"""),
				json.readTree(json.writeValueAsString(rules)));
	}

	@Test
	void collapsesRepeatedAlternativesButKeepsEachAttribute() {
		List<CredentialAccessBoundaryRule> rules = parser.parse(cab(
				"bucket",
				CredentialAccessBoundaryParser.OBJECT_VIEWER,
				"resource.name.startsWith('projects/_/buckets/bucket/objects/data/')"
						+ " || api.getAttribute('storage.googleapis.com/objectListPrefix', '').startsWith('data/')"
						+ " || resource.name.startsWith(\"projects/_/buckets/bucket/objects/data/\")"
						+ " || api.getAttribute('storage.googleapis.com/objectListPrefix', '').startsWith('data/')"));

		assertEquals(List.of(
						CredentialAccessBoundaryCondition.resourceName("projects/_/buckets/bucket/objects/data/"),
						CredentialAccessBoundaryCondition.listPrefix("data/")),
				rules.getFirst().getConditions());
	}

	@Test
	void rejectsConjunctionOfConditions() {
		assertInvalidGrant(cab(
				"bucket",
				CredentialAccessBoundaryParser.LEGACY_OBJECT_READER,
				"resource.name.startsWith('projects/_/buckets/bucket/objects/a')"
						+ " && resource.name.startsWith('projects/_/buckets/bucket/objects/b')"));
	}

	@Test
	void rejectsUnsupportedResource() {
		assertInvalidGrant(cab(
				"bucket",
				CredentialAccessBoundaryParser.LEGACY_OBJECT_READER,
				"resource.name.startsWith('projects/_/buckets/bucket/objects/data/')")
				.replace("storage.googleapis.com", "pubsub.googleapis.com"));
	}

	@Test
	void rejectsUnsupportedPermission() {
		assertInvalidGrant(cab(
				"bucket",
				"inRole:roles/storage.admin",
				"resource.name.startsWith('projects/_/buckets/bucket/objects/data/')"));
	}

	@Test
	void rejectsUnsupportedExpression() {
		assertInvalidGrant(cab(
				"bucket",
				CredentialAccessBoundaryParser.LEGACY_OBJECT_READER,
				"resource.name == 'projects/_/buckets/bucket/objects/data/file'"));
	}

	@Test
	void rejectsAvailabilityConditionWithoutExpression() {
		assertInvalidGrant(cabWithoutCondition(
				"bucket", CredentialAccessBoundaryParser.OBJECT_VIEWER)
				.replace("\"availablePermissions\"", "\"availabilityCondition\": {},\n"
						+ "        \"availablePermissions\""));
	}

	@Test
	void rejectsMalformedJson() {
		assertInvalidGrant("{not-json");
	}

	private static void assertInvalidGrant(String options) {
		GcpException ex = assertThrows(GcpException.class,
				() -> new CredentialAccessBoundaryParser(JacksonConfig.jsonMapper()).parse(options));

		assertEquals("INVALID_ARGUMENT", ex.getGcpStatus());
		assertEquals("invalid_grant", ex.getReason());
	}

	static String cab(String bucket, String permission, String expression) {
		return """
				{
				  "accessBoundary": {
					"accessBoundaryRules": [
					  {
						"availableResource": "//storage.googleapis.com/projects/_/buckets/%s",
						"availablePermissions": ["%s"],
						"availabilityCondition": {
						  "expression": "%s"
						}
					  }
					]
				  }
				}
				""".formatted(bucket, permission, expression.replace("\\", "\\\\").replace("\"", "\\\""));
	}

	private static String cabWithoutCondition(String bucket, String permission) {
		return """
				{
				  "accessBoundary": {
					"accessBoundaryRules": [
					  {
						"availableResource": "//storage.googleapis.com/projects/_/buckets/%s",
						"availablePermissions": ["%s"]
					  }
					]
				  }
				}
				""".formatted(bucket, permission);
	}
}
