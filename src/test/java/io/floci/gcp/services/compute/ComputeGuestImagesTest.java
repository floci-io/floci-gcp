package io.floci.gcp.services.compute;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.docker.ContainerBuilder;
import io.floci.gcp.core.common.docker.ContainerLifecycleManager;
import io.floci.gcp.core.common.docker.ImageCacheService;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ComputeGuestImagesTest {

    @Test
    void systemdNeedsDocker28AndCgroupV2() {
        assertEquals("", ComputeGuestImages.unsupported("28.0.1", "2", null));
        assertEquals("", ComputeGuestImages.unsupported("29.10.2", "2", List.of("name=cgroupns")));
        assertFalse(ComputeGuestImages.unsupported("27.5.1", "2", null).isEmpty());
        assertFalse(ComputeGuestImages.unsupported("29.0.0", "1", null).isEmpty());
        assertFalse(ComputeGuestImages.unsupported(null, null, null).isEmpty());
        assertFalse(ComputeGuestImages.unsupported("29.0.0", "2", List.of("name=rootless")).isEmpty());
        assertFalse(ComputeGuestImages.unsupported("29.0.0", "2", List.of("name=userns")).isEmpty());
    }

    @Test
    void theTagNamesTheBaseAndChangesWithIt() {
        Pattern dockerTag = Pattern.compile("floci-gcp-compute-guest:[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}");
        String tag = ComputeGuestImages.tag("quay.io/centos/centos:stream9", false, ComputeGuestImages.recipe());
        String longTag = ComputeGuestImages.tag("registry.example.com/" + "a".repeat(200), false, ComputeGuestImages.recipe());

        assertTrue(dockerTag.matcher(tag).matches(), tag);
        assertTrue(tag.startsWith("floci-gcp-compute-guest:quay.io-centos-centos-stream9-"), tag);
        assertTrue(dockerTag.matcher(longTag).matches(), longTag);
        assertNotEquals(tag, ComputeGuestImages.tag("debian:12", false, ComputeGuestImages.recipe()));
        Map<String, byte[]> changed = new LinkedHashMap<>(ComputeGuestImages.recipe());
        changed.put("install.sh", new byte[0]);
        assertNotEquals(tag, ComputeGuestImages.tag("quay.io/centos/centos:stream9", true, ComputeGuestImages.recipe()));
        assertNotEquals(tag, ComputeGuestImages.tag("quay.io/centos/centos:stream9", false, changed));
    }

    @Test
    void everyCallerThatWaitsForABuildIsToldAndAFailedBuildIsNotRepeated() throws Exception {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().compute().systemd()).thenReturn(true);
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class, RETURNS_DEEP_STUBS);
        when(containerBuilder.newContainer(anyString()).build().image()).thenReturn("image");
        DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        when(docker.infoCmd().exec().getServerVersion()).thenReturn("29.0.0");
        when(docker.infoCmd().exec().getCGroupVersion()).thenReturn("2");
        // unstubbed, the deep stub would record an answer at call time, which two callers cannot do at once
        when(docker.infoCmd().exec().getSecurityOptions()).thenReturn(List.of());
        when(docker.inspectImageCmd("image").exec()).thenThrow(new NotFoundException("no such image"));
        CountDownLatch waiting = new CountDownLatch(2);
        when(docker.buildImageCmd(any(InputStream.class))).thenAnswer(invocation -> {
            // Ends only once both callers were told to wait.
            assertTrue(waiting.await(5, TimeUnit.SECONDS));
            throw new IllegalStateException("no network");
        });
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.getDockerClient()).thenReturn(docker);
        when(lifecycleManager.getStreamingDockerClient()).thenReturn(docker);
        doAnswer(invocation -> invocation.<Callable<?>>getArgument(1).call())
                .when(lifecycleManager).runDockerApi(anyString(), any());
        ComputeGuestImages images = new ComputeGuestImages(config, containerBuilder, lifecycleManager,
                mock(ImageCacheService.class));

        ExecutorService callers = Executors.newFixedThreadPool(2);
        try {
            Future<String> first = callers.submit(() -> images.imageFor("debian:12", false, waiting::countDown));
            Future<String> second = callers.submit(() -> images.imageFor("debian:12", false, waiting::countDown));
            for (Future<String> caller : List.of(first, second)) {
                ExecutionException failed = assertThrows(ExecutionException.class, () -> caller.get(10, TimeUnit.SECONDS));
                assertTrue(failed.getCause().getMessage().endsWith("no network"), failed.getCause().getMessage());
            }
        } finally {
            callers.shutdownNow();
        }
        verify(docker).buildImageCmd(any(InputStream.class));
    }

    @Test
    void switchedOffItNeverAsksDocker() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().compute().systemd()).thenReturn(false);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        ComputeGuestImages images = new ComputeGuestImages(config, mock(ContainerBuilder.class), lifecycleManager,
                mock(ImageCacheService.class));

        assertNull(images.imageFor("debian:12", false, () -> {}));
        verifyNoInteractions(lifecycleManager);
    }
}
