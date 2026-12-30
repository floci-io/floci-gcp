package io.floci.gcp.services.gke;

/** A running pod as the metadata server needs it, with the parts of it that never change. */
record GkePod(String nodeName, String namespace, String serviceAccount) {
}
