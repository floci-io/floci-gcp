package io.floci.gcp.lifecycle;

import io.floci.core.docker.ContainerTeardown;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageFactory;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.ServiceRegistry;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EmulatorInfoControllerTest {

    @Test
    void stateResetStopsContainerTeardownsBeforeWipingState() {
        ContainerTeardown teardown = mock(ContainerTeardown.class);
        Resettable resettable = mock(Resettable.class);
        StorageFactory storageFactory = mock(StorageFactory.class);
        EmulatorInfoController controller = new EmulatorInfoController(
                mock(ServiceRegistry.class), new InitLifecycleState(), mock(EmulatorConfig.class),
                storageFactory, mockInstance(resettable), mockInstance(teardown));

        Response response = controller.reset();

        assertEquals(200, response.getStatus());
        InOrder order = inOrder(teardown, resettable, storageFactory);
        order.verify(teardown).beginTeardown();
        order.verify(teardown).stopManagedContainers();
        order.verify(resettable).clear();
        order.verify(storageFactory).clearAll();
        // A reset is not a shutdown: beginShutdown would stop the GKE readiness poller on every
        // reset and leave post-reset real-mode clusters PROVISIONING forever.
        verify(teardown, never()).beginShutdown();
    }

    @SuppressWarnings("unchecked")
    private static <T> Instance<T> mockInstance(T value) {
        Instance<T> instance = mock(Instance.class);
        when(instance.get()).thenReturn(value);
        when(instance.iterator()).thenAnswer(inv -> List.of(value).iterator());
        return instance;
    }
}
