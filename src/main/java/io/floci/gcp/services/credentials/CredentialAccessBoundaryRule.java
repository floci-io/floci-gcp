package io.floci.gcp.services.credentials;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.List;

@RegisterForReflection
public class CredentialAccessBoundaryRule {

	private String bucket;
	/**
	 * {@code ""} on a rule without a condition, as earlier versions stored it, so they can still
	 * evaluate it. A non-empty value is read only from tokens stored before conditions kept their
	 * alternatives: one object prefix that stood for both a {@code resource.name} and an
	 * {@code objectListPrefix} test. A rule with {@link #conditions} has none.
	 */
	@JsonInclude(JsonInclude.Include.NON_NULL)
	private String objectPrefix;
	private List<String> availablePermissions = new ArrayList<>();
	/** The condition's {@code ||} alternatives, or {@code null} for a rule without a condition. */
	@JsonInclude(JsonInclude.Include.NON_NULL)
	private List<CredentialAccessBoundaryCondition> conditions;

	public CredentialAccessBoundaryRule() {
	}

	public CredentialAccessBoundaryRule(String bucket, List<String> availablePermissions) {
		this.bucket = bucket;
		this.objectPrefix = "";
		this.availablePermissions = new ArrayList<>(availablePermissions);
	}

	public CredentialAccessBoundaryRule(String bucket, List<String> availablePermissions,
			List<CredentialAccessBoundaryCondition> conditions) {
		this.bucket = bucket;
		this.availablePermissions = new ArrayList<>(availablePermissions);
		this.conditions = new ArrayList<>(conditions);
	}

	static String bucketResourceName(String bucket) {
		return "projects/_/buckets/" + bucket;
	}

	static String objectResourceName(String bucket, String objectName) {
		return bucketResourceName(bucket) + "/objects/" + objectName;
	}

	/**
	 * Whether the rule's condition holds for a request on {@code resourceName} whose
	 * {@code objectListPrefix} attribute is {@code listPrefix}.
	 */
	boolean conditionHolds(String resourceName, String listPrefix) {
		List<CredentialAccessBoundaryCondition> alternatives = effectiveConditions();
		return alternatives == null
				|| alternatives.stream().anyMatch(condition -> condition.matches(resourceName, listPrefix));
	}

	private List<CredentialAccessBoundaryCondition> effectiveConditions() {
		if (conditions != null || objectPrefix == null || objectPrefix.isEmpty()) {
			return conditions;
		}
		return List.of(
				CredentialAccessBoundaryCondition.objectName(bucket, objectPrefix),
				CredentialAccessBoundaryCondition.listPrefix(objectPrefix));
	}

	public String getBucket() {
		return bucket;
	}

	public void setBucket(String bucket) {
		this.bucket = bucket;
	}

	public String getObjectPrefix() {
		return objectPrefix;
	}

	public void setObjectPrefix(String objectPrefix) {
		this.objectPrefix = objectPrefix;
	}

	public List<String> getAvailablePermissions() {
		return availablePermissions;
	}

	public void setAvailablePermissions(List<String> availablePermissions) {
		this.availablePermissions = availablePermissions == null
				? new ArrayList<>()
				: new ArrayList<>(availablePermissions);
	}

	public List<CredentialAccessBoundaryCondition> getConditions() {
		return conditions;
	}

	public void setConditions(List<CredentialAccessBoundaryCondition> conditions) {
		this.conditions = conditions == null ? null : new ArrayList<>(conditions);
	}
}
