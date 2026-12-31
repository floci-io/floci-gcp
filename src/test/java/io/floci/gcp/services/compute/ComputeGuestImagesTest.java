package io.floci.gcp.services.compute;

import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.docker.ContainerBuilder;
import io.floci.gcp.core.common.docker.ContainerLifecycleManager;
import io.floci.gcp.core.common.docker.ImageCacheService;
import org.junit.jupiter.api.Test;

import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ComputeGuestImagesTest {

    @Test
    void systemdNeedsDocker28AndCgroupV2() {
        assertEquals("", ComputeGuestImages.unsupported("28.0.1", "2"));
        assertEquals("", ComputeGuestImages.unsupported("29.10.2", "2"));
        assertFalse(ComputeGuestImages.unsupported("27.5.1", "2").isEmpty());
        assertFalse(ComputeGuestImages.unsupported("29.0.0", "1").isEmpty());
        assertFalse(ComputeGuestImages.unsupported(null, null).isEmpty());
    }

    @Test
    void theTagNamesTheBaseAndChangesWithIt() {
        Pattern dockerTag = Pattern.compile("floci-gcp-compute-guest:[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}");
        String tag = ComputeGuestImages.tag("quay.io/centos/centos:stream9", ComputeGuestImages.recipe());
        String longTag = ComputeGuestImages.tag("registry.example.com/" + "a".repeat(200), ComputeGuestImages.recipe());

        assertTrue(dockerTag.matcher(tag).matches(), tag);
        assertTrue(tag.startsWith("floci-gcp-compute-guest:quay.io-centos-centos-stream9-"), tag);
        assertTrue(dockerTag.matcher(longTag).matches(), longTag);
        assertNotEquals(tag, ComputeGuestImages.tag("debian:12", ComputeGuestImages.recipe()));
    }

    @Test
    void switchedOffItNeverAsksDocker() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().compute().systemd()).thenReturn(false);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        ComputeGuestImages images = new ComputeGuestImages(config, mock(ContainerBuilder.class), lifecycleManager,
                mock(ImageCacheService.class));

        assertNull(images.imageFor("debian:12", () -> {}));
        verifyNoInteractions(lifecycleManager);
    }
}
