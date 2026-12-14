package io.floci.gcp.services.gke;

import io.floci.gcp.core.common.MediaTypes;
import jakarta.inject.Singleton;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

/**
 * {@link GkeTokenWebhookController} on the path that clusters created by earlier floci-gcp releases carry in their webhook
 * kubeconfig. The k3s API server calls it on every request and the user cannot change it, so it keeps
 * answering, without a deprecation warning, until an emulator major release.
 * New clusters get {@link GkeTokenWebhookController#PATH}.
 */
@Singleton
@Path(LegacyGkeTokenWebhookController.PATH)
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class LegacyGkeTokenWebhookController extends GkeTokenWebhookController {

    static final String PATH = "/_floci-gcp/gke/token-webhook";
}
