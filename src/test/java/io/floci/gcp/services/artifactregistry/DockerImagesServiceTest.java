package io.floci.gcp.services.artifactregistry;

import com.google.devtools.artifactregistry.v1.DockerImage;
import com.google.devtools.artifactregistry.v1.ListDockerImagesResponse;
import com.google.longrunning.Operation;
import io.floci.core.docker.CurrentContainerNetworkResolver;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.LocationCatalog;
import io.floci.gcp.services.iam.IamServices;
import io.floci.gcp.services.operations.LongRunningOperationsService;
import io.floci.gcp.testing.Gate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DockerImagesServiceTest {

    private static final String REPOSITORY = "projects/p1/locations/us-central1/repositories/app";
    private static final DockerImagePath WEB = image("us-central1-docker.pkg.dev/p1/app/web");
    private static final String MANIFEST_TYPE = "application/vnd.oci.image.manifest.v1+json";
    private static final String INDEX_TYPE = "application/vnd.oci.image.index.v1+json";
    private static final String IMMUTABLE = "{\"format\":\"DOCKER\",\"dockerConfig\":{\"immutableTags\":true}}";

    private static final String DIGEST = "sha256:" + "a".repeat(64);

    private final DockerRegistry registry = mock(DockerRegistry.class);
    private final CurrentContainerNetworkResolver ownContainer = mock(CurrentContainerNetworkResolver.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private StorageBackend<String, String> images = new InMemoryStorage<>();
    private ArtifactRegistryService service;

    @BeforeEach
    void setUp() {
        when(config.services().artifactregistry().enabled()).thenReturn(true);
        when(config.port()).thenReturn(4588);
        when(ownContainer.resolvePublishedPort(4588)).thenReturn(OptionalInt.empty());
        answer(201);
        service = service(new InMemoryStorage<>());
        create("{\"format\":\"DOCKER\"}");
    }

    @Test
    void aPushedImageIsReadAndListedUnderItsDigest() {
        push(WEB, "v1", manifest("one"));
        DockerImagePath nested = image("us-central1-docker.pkg.dev/p1/app/team/api");
        push(nested, "v1", manifest("one"));

        List<DockerImage> listed = list(0, null).getDockerImagesList();
        assertEquals(2, listed.size());
        DockerImage api = listed.get(0);
        assertTrue(api.getName().startsWith(REPOSITORY + "/dockerImages/team%2Fapi@sha256:"), api.getName());
        assertTrue(api.getUri().startsWith("us-central1-docker.pkg.dev/p1/app/team/api@sha256:"), api.getUri());
        assertEquals(List.of("v1"), api.getTagsList());
        assertEquals(MANIFEST_TYPE, api.getMediaType());
        assertEquals(10 + 100 + 1000, api.getImageSizeBytes());
        assertTrue(api.hasUploadTime() && api.hasUpdateTime());
        // The slash arrives decoded or, from a client that escapes the name again, encoded.
        String digest = api.getName().substring(api.getName().indexOf('@'));
        assertEquals(api, service.getDockerImage(REPOSITORY, "team/api" + digest));
        assertEquals(api, service.getDockerImage(REPOSITORY, "team%2Fapi" + digest));
        assertStatus("NOT_FOUND", () -> service.getDockerImage(REPOSITORY, "web@sha256:0"));
        assertStatus("NOT_FOUND", () -> service.getDockerImage(REPOSITORY + "2", "team/api" + digest));
    }

    @Test
    void anIndexNamesTheManifestsOfItsPlatforms() {
        push(WEB, "v1", INDEX_TYPE, """
                {"manifests":[{"digest":"sha256:a","mediaType":"m","size":5,
                               "platform":{"architecture":"arm","os":"linux","variant":"v7"}},
                              {"digest":"sha256:b","mediaType":"m","size":5,
                               "platform":{"architecture":"amd64","os":"windows","os.version":"10.0",
                                           "os.features":["win32k"]}}]}""");

        DockerImage index = list(0, null).getDockerImages(0);
        assertEquals(INDEX_TYPE, index.getMediaType());
        assertEquals("sha256:a", index.getImageManifests(0).getDigest());
        assertEquals("v7", index.getImageManifests(0).getVariant());
        assertEquals("10.0", index.getImageManifests(1).getOsVersion());
        assertEquals(List.of("win32k"), index.getImageManifests(1).getOsFeaturesList());
    }

    @Test
    void aTagMovesToTheImagePushedLast() {
        push(WEB, "latest", manifest("one"));
        push(WEB, "v1", manifest("one"));
        push(WEB, "latest", manifest("two"));
        // Another image of the repository keeps its own tags.
        push(image("us-central1-docker.pkg.dev/p1/app/web2"), "latest", manifest("three"));

        List<List<String>> tags = list(0, null).getDockerImagesList().stream()
                .map(image -> List.copyOf(image.getTagsList())).toList();
        assertEquals(3, tags.size());
        assertTrue(tags.contains(List.of("v1")), tags.toString());
        assertEquals(2, tags.stream().filter(List.of("latest")::equals).count(), tags.toString());
    }

    @Test
    void anImmutableTagKeepsItsImage() {
        service.updateRepository(REPOSITORY, IMMUTABLE, "dockerConfig");
        push(WEB, "v1", manifest("one"));
        String digest = list(0, null).getDockerImages(0).getName().replaceFirst(".*@", "");
        when(registry.manifestDigest(anyString(), eq(service.storedImageName(WEB)), eq("v1")))
                .thenReturn(Optional.of(digest));
        push(WEB, "v1", manifest("one"));
        // The registry knows the tag even when a crash lost its record.
        images.clear();

        GcpException refused = assertThrows(GcpException.class, () -> push(WEB, "v1", manifest("two")));

        assertEquals("cannot update tag v1. The repository has enabled tag immutability", refused.getMessage());
        assertEquals(400, refused.getHttpStatus());
        verify(registry, never())
                .putManifest(anyString(), anyString(), eq("v1"), anyString(), eq(bytes(manifest("two"))));
        push(WEB, "v2", manifest("two"));
        assertEquals(1, list(0, null).getDockerImagesCount());
    }

    @Test
    void aTagIsNeverOnNoImageWhileItMoves() {
        List<Long> tagged = new ArrayList<>();
        images = new InMemoryStorage<>() {
            @Override
            public void put(String key, String value) {
                super.put(key, value);
                count();
            }

            @Override
            public void apply(StorageBatch<String, String> batch) {
                super.apply(batch);
                count();
            }

            private void count() {
                tagged.add(scan(key -> true).stream().filter(image -> image.contains("latest")).count());
            }
        };
        service = service(new InMemoryStorage<>());
        create("{\"format\":\"DOCKER\"}");

        push(WEB, "latest", manifest("one"));
        push(WEB, "latest", manifest("two"));

        assertEquals(List.of(1L, 1L), tagged);
    }

    @Test
    void aPushIsRecordedOnDiskAndADeleteRemovesTheRepositoryFirst() {
        List<String> writes = new ArrayList<>();
        images = new InMemoryStorage<>() {
            @Override
            public void checkpoint() {
                writes.add("images saved");
            }

            @Override
            public void deleteAllAtomically(Set<String> keys) {
                writes.add("images deleted");
                super.deleteAllAtomically(keys);
            }
        };
        service = service(new InMemoryStorage<>() {
            @Override
            public void deleteDurably(String key) {
                writes.add("repository deleted");
                super.deleteDurably(key);
            }
        });
        create("{\"format\":\"DOCKER\"}");

        push(WEB, "v1", manifest("one"));
        service.deleteRepository(REPOSITORY);

        assertEquals(List.of("images saved", "repository deleted", "images deleted", "images saved"), writes);
    }

    @Test
    void aManifestTheRegistryRefusesIsNotRecorded() {
        push(WEB, "v1", manifest("one"));
        answer(400);

        assertEquals(400, push(WEB, "v1", "not a manifest").statusCode());

        assertEquals(1, list(0, null).getDockerImagesCount());
        assertEquals(List.of("v1"), list(0, null).getDockerImages(0).getTagsList());
    }

    @Test
    void imagesAreListedInPages() {
        for (String tag : List.of("a", "b", "c")) {
            push(WEB, tag, manifest(tag));
        }

        ListDockerImagesResponse first = list(2, null);
        ListDockerImagesResponse second = list(2, first.getNextPageToken());

        assertEquals(2, first.getDockerImagesCount());
        assertEquals(1, second.getDockerImagesCount());
        assertEquals("", second.getNextPageToken());
        assertStatus("NOT_FOUND", () -> service.listDockerImages(REPOSITORY + "2", 0, null, null));
        assertStatus("INVALID_ARGUMENT", () -> service.listDockerImages(REPOSITORY, 0, null, "tags"));
    }

    @Test
    void aNewRepositoryOfTheSameNameHasNoneOfTheOldImages() {
        push(WEB, "v1", manifest("one"));
        String stored = service.storedImageName(WEB);

        service.deleteRepository(REPOSITORY);

        assertTrue(images.isEmpty());
        assertEquals("Repository \"app\" not found",
                assertThrows(GcpException.class, () -> service.storedImageName(WEB)).getMessage());
        create("{\"format\":\"DOCKER\"}");
        assertEquals(0, list(0, null).getDockerImagesCount());
        assertNotEquals(stored, service.storedImageName(WEB));
    }

    @Test
    void aNewRepositoryHasNoImagesLeftUnderItsName() {
        push(WEB, "v1", manifest("one"));
        // As after a state reset during the push: the repository is gone and the record is not.
        service = service(new InMemoryStorage<>());

        create(IMMUTABLE);

        assertEquals(0, list(0, null).getDockerImagesCount());
        assertEquals(201, push(WEB, "v1", manifest("two")).statusCode());
    }

    @Test
    void anUpdateKeepsTheImages() {
        String stored = service.storedImageName(WEB);

        service.updateRepository(REPOSITORY, "{\"description\":\"two\"}", null);

        assertEquals(stored, service.storedImageName(WEB));
    }

    @Test
    void aPushToARepositoryBeingDeletedFails() throws Exception {
        Gate gate = new Gate();
        service = service(new InMemoryStorage<>() {
            @Override
            public void delete(String key) {
                gate.pass();
                super.delete(key);
            }
        });
        create("{\"format\":\"DOCKER\"}");

        FutureTask<Operation> delete = new FutureTask<>(() -> service.deleteRepository(REPOSITORY));
        FutureTask<Object> push = new FutureTask<>(() -> push(WEB, "v1", manifest("one")));
        gate.runSecondWhileFirstIsInside(delete, push);

        delete.get(10, TimeUnit.SECONDS);
        ExecutionException failure = assertThrows(ExecutionException.class, () -> push.get(10, TimeUnit.SECONDS));
        assertEquals("NOT_FOUND", ((GcpException) failure.getCause()).getGcpStatus());
        assertTrue(images.isEmpty());
    }

    @Test
    void aDeleteRemovesTheImageBeingPushed() throws Exception {
        Gate gate = new Gate();
        images = new InMemoryStorage<>() {
            @Override
            public void apply(StorageBatch<String, String> batch) {
                if (!batch.puts().isEmpty()) {
                    gate.pass();
                }
                super.apply(batch);
            }
        };
        service = service(new InMemoryStorage<>());
        create("{\"format\":\"DOCKER\"}");

        FutureTask<Object> push = new FutureTask<>(() -> push(WEB, "v1", manifest("one")));
        FutureTask<Operation> delete = new FutureTask<>(() -> service.deleteRepository(REPOSITORY));
        gate.runSecondWhileFirstIsInside(push, delete);

        push.get(10, TimeUnit.SECONDS);
        delete.get(10, TimeUnit.SECONDS);
        assertTrue(images.isEmpty());
    }

    @ParameterizedTest
    @CsvSource({
            "us-central1-docker.pkg.dev/p1/app/web:v1, v1",
            "us-central1-docker.pkg.dev/p1/app/web, latest",
            "us-central1-docker.pkg.dev/p1/app/web@DIGEST, DIGEST",
            "us-central1-docker.pkg.dev/p1/app/web:v1@DIGEST, DIGEST"})
    void anImageOfARepositoryHereIsPulledFromHereByItsDigest(String image, String reference) {
        when(registry.manifestDigest(eq("http://registry"), eq(service.storedImageName(WEB)),
                eq(reference.replace("DIGEST", DIGEST)))).thenReturn(Optional.of(DIGEST));

        assertEquals("localhost:4588/us-central1-docker.pkg.dev/p1/app/web@" + DIGEST,
                service.pullAddress(image.replace("DIGEST", DIGEST)));

        when(ownContainer.resolvePublishedPort(4588)).thenReturn(OptionalInt.of(4600));
        assertEquals("localhost:4600/us-central1-docker.pkg.dev/p1/app/web@" + DIGEST,
                service.pullAddress(image.replace("DIGEST", DIGEST)));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "busybox", "busybox:1.37", "gcr.io/p1/app/web:v1", "us-central1-docker.pkg.dev/p1/other/web:v1",
            "us-central1-docker.pkg.dev/p2/app/web:v1", "us-docker.pkg.dev/p1/app/web:v1",
            "us-central1-docker.pkg.dev/p1/app", "localhost:4588/us-central1-docker.pkg.dev/p1/app/web:v1", ""})
    void anyOtherImageIsPulledAsItIsNamed(String image) {
        assertEquals(image, service.pullAddress(image));
        verify(registry, never()).ensureReady();
    }

    @Test
    void withoutARegistryImagesArePulledAsTheyAreNamed() {
        String image = "us-central1-docker.pkg.dev/p1/app/web:v1";
        when(config.services().artifactregistry().mock()).thenReturn(true);
        assertEquals(image, service.pullAddress(image));
        when(config.services().artifactregistry().mock()).thenReturn(false);
        when(config.services().artifactregistry().enabled()).thenReturn(false);
        assertEquals(image, service.pullAddress(image));
        verify(registry, never()).ensureReady();
    }

    @Test
    void anImageThatWasNotPushedIsNotLookedForElsewhere() {
        when(registry.manifestDigest(anyString(), anyString(), anyString())).thenReturn(Optional.empty());

        GcpException missing = assertThrows(GcpException.class,
                () -> service.pullAddress("us-central1-docker.pkg.dev/p1/app/web:v1"));
        assertEquals("NOT_FOUND", missing.getGcpStatus());
        assertEquals("Image 'us-central1-docker.pkg.dev/p1/app/web:v1' not found.", missing.getMessage());
    }

    @ParameterizedTest
    @CsvSource({
            "us-central1-docker.pkg.dev/p1/app/web, projects/p1/locations/us-central1/repositories/app, web",
            "us-docker.pkg.dev/p1/gcr.io/team/web, projects/p1/locations/us/repositories/gcr.io, team/web",
            "us-docker.pkg.dev/example.com/p1/app/web, projects/example.com:p1/locations/us/repositories/app, web"})
    void imageAddressesNameTheirRepository(String address, String repository, String image) {
        DockerImagePath path = image(address);

        assertEquals(repository, path.repository());
        assertEquals(image, path.image());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "us-docker.pkg.dev/p1/app", "us-docker.pkg.dev/example.com/p1/app", "us-docker.pkg.dev/p1/app/../web",
            "us-docker.pkg.dev/p1/app/Web", "us-docker.pkg.dev/p1//web", "us-maven.pkg.dev/p1/app/web"})
    void otherAddressesAreRefused(String address) {
        assertEquals(Optional.empty(), DockerImagePath.parse(address));
    }

    @Test
    void aLongAddressIsReadWithoutOverflowingTheStack() {
        assertEquals(Optional.empty(), DockerImagePath.parse("us-docker.pkg.dev/p1/app/" + "a/".repeat(2000) + "A"));
        assertEquals(Optional.empty(), DockerImagePath.parse("us-docker.pkg.dev/p1/app/" + "a.".repeat(2000)));
        assertEquals(Optional.empty(), DockerImagePath.parse("us-docker.pkg.dev/" + "a.".repeat(2000) + "/p1/app"));
        assertEquals("a__b--c.d", image("us-docker.pkg.dev/p1/app/a__b--c.d").image());
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private ArtifactRegistryService service(StorageBackend<String, String> repositories) {
        LongRunningOperationsService operations = mock(LongRunningOperationsService.class);
        when(operations.done(anyString(), any(), any())).thenReturn(Operation.getDefaultInstance());
        return new ArtifactRegistryService(repositories, images, registry, ownContainer, operations,
                IamServices.inMemory(), LocationCatalog.lenient(), null, config);
    }

    private void create(String repository) {
        service.createRepository("p1", "us-central1", "app", repository);
    }

    @SuppressWarnings("unchecked")
    private void answer(int status) {
        HttpResponse<String> answer = mock(HttpResponse.class);
        when(answer.statusCode()).thenReturn(status);
        when(registry.ensureReady()).thenReturn("http://registry");
        when(registry.putManifest(eq("http://registry"), anyString(), anyString(), anyString(), any()))
                .thenReturn(answer);
    }

    private HttpResponse<String> push(DockerImagePath image, String reference, String manifest) {
        return push(image, reference, MANIFEST_TYPE, manifest);
    }

    private HttpResponse<String> push(DockerImagePath image, String reference, String mediaType, String manifest) {
        return service.pushManifest(image, reference, mediaType, bytes(manifest));
    }

    private ListDockerImagesResponse list(int pageSize, String pageToken) {
        return service.listDockerImages(REPOSITORY, pageSize, pageToken, null);
    }

    private static String manifest(String content) {
        return "{\"annotations\":{\"content\":\"" + content + "\"},\"config\":{\"size\":10},"
                + "\"layers\":[{\"size\":100},{\"size\":1000}]}";
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static DockerImagePath image(String address) {
        return DockerImagePath.parse(address).orElseThrow();
    }

    private static void assertStatus(String status, Executable call) {
        assertEquals(status, assertThrows(GcpException.class, call).getGcpStatus());
    }
}
