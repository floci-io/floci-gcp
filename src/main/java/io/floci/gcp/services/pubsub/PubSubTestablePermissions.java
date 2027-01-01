package io.floci.gcp.services.pubsub;

import io.floci.gcp.services.iam.IamService;

import java.util.Set;

/**
 * The permissions that testIamPermissions takes for each kind of resource. These are the ones that the IAM API lists
 * for it ({@code permissions:queryTestablePermissions}).
 */
final class PubSubTestablePermissions {

    private static final Set<String> TOPIC = Set.of(
            "pubsub.topics.attachSubscription", "pubsub.topics.createTagBinding", "pubsub.topics.delete",
            "pubsub.topics.deleteTagBinding", "pubsub.topics.detachSubscription", "pubsub.topics.get",
            "pubsub.topics.getIamPolicy", "pubsub.topics.listEffectiveTags", "pubsub.topics.listTagBindings",
            "pubsub.topics.publish", "pubsub.topics.setIamPolicy", "pubsub.topics.update", "pubsub.topics.updateTag");
    private static final Set<String> SUBSCRIPTION = Set.of(
            "pubsub.subscriptions.consume", "pubsub.subscriptions.createTagBinding", "pubsub.subscriptions.delete",
            "pubsub.subscriptions.deleteTagBinding", "pubsub.subscriptions.get", "pubsub.subscriptions.getIamPolicy",
            "pubsub.subscriptions.listEffectiveTags", "pubsub.subscriptions.listTagBindings",
            "pubsub.subscriptions.setIamPolicy", "pubsub.subscriptions.update");
    private static final Set<String> SNAPSHOT = Set.of(
            "pubsub.snapshots.createTagBinding", "pubsub.snapshots.delete", "pubsub.snapshots.deleteTagBinding",
            "pubsub.snapshots.get", "pubsub.snapshots.getIamPolicy", "pubsub.snapshots.listEffectiveTags",
            "pubsub.snapshots.listTagBindings", "pubsub.snapshots.seek", "pubsub.snapshots.setIamPolicy",
            "pubsub.snapshots.update");
    private static final Set<String> SCHEMA = Set.of(
            "pubsub.schemas.attach", "pubsub.schemas.commit", "pubsub.schemas.delete", "pubsub.schemas.get",
            "pubsub.schemas.getIamPolicy", "pubsub.schemas.listRevisions", "pubsub.schemas.rollback",
            "pubsub.schemas.setIamPolicy");

    private PubSubTestablePermissions() {}

    static void register(IamService iamService) {
        iamService.registerTestablePermissions("projects/*/topics/*", TOPIC);
        iamService.registerTestablePermissions("projects/*/subscriptions/*", SUBSCRIPTION);
        iamService.registerTestablePermissions("projects/*/snapshots/*", SNAPSHOT);
        iamService.registerTestablePermissions("projects/*/schemas/*", SCHEMA);
    }
}
