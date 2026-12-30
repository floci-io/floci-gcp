package io.floci.gcp.services.gke;

import java.util.Map;

/** The parts of a Kubernetes service account that can change while its pods run. */
record GkeServiceAccount(String uid, Map<String, String> annotations) {
}
