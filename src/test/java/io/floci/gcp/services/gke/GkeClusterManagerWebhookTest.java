package io.floci.gcp.services.gke;

import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.docker.ContainerBuilder;
import io.floci.gcp.core.common.docker.ContainerDetector;
import io.floci.gcp.core.common.docker.ContainerLifecycleManager;
import io.floci.gcp.core.common.docker.DockerHostResolver;
import io.floci.gcp.core.common.docker.PortAllocator;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A new cluster's token-webhook kubeconfig names the {@code /_floci/gke} path. */
class GkeClusterManagerWebhookTest {

    @Test
    void newClustersGetTheFlociPrefixedWebhookUrl() {
        DockerHostResolver hostResolver = mock(DockerHostResolver.class);
        when(hostResolver.resolve()).thenReturn("host.docker.internal");
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.port()).thenReturn(4588);
        GkeClusterManager manager = new GkeClusterManager(mock(ContainerBuilder.class),
                mock(ContainerLifecycleManager.class), mock(ContainerDetector.class), new PortAllocator(),
                hostResolver, config);

        String url = manager.webhookUrl();
        String kubeconfig = GkeClusterManager.buildWebhookKubeconfig(url);

        assertEquals("http://host.docker.internal:4588/_floci/gke/token-webhook", url);
        assertTrue(kubeconfig.contains("server: http://host.docker.internal:4588/_floci/gke/token-webhook"),
                kubeconfig);
        assertFalse(kubeconfig.contains("_floci-gcp"), kubeconfig);
    }
}
