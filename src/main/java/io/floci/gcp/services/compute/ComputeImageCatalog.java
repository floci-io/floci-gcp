package io.floci.gcp.services.compute;

import io.floci.core.json.CoreJackson;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.JsonNodes;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Maps a Compute image to the Docker image an instance container runs. An entry matches an image whose
 * {@code family} equals its family, or whose name starts with one of its prefixes; an unmatched image runs
 * {@code floci-gcp.services.compute.default-image}. An entry's optional {@code cloudInit} ({@code per-instance} or
 * {@code every-boot}) marks images that run cloud-init with the instance's {@code user-data}, and its optional
 * {@code docker} images that ship Docker, as Container-Optimized OS does.
 * {@code image-catalog-path} replaces the bundled catalog.
 */
@ApplicationScoped
public class ComputeImageCatalog {
    private static final Logger LOG = Logger.getLogger(ComputeImageCatalog.class);
    private static final String BUNDLED = "compute/image-catalog.json";

    /**
     * Whether an image runs cloud-init at boot, as the public images that ship it do: once per instance for its
     * per-instance modules, or with write_files and runcmd on every boot as on Container-Optimized OS.
     */
    public enum CloudInit { NONE, PER_INSTANCE, EVERY_BOOT }

    record Entry(String family, List<String> prefixes, String dockerImage, CloudInit cloudInit, boolean docker) {}

    private final EmulatorConfig config;
    private volatile List<Entry> entries;

    @Inject
    public ComputeImageCatalog(EmulatorConfig config) {
        this.config = config;
    }

    /** The Docker image for an image resource with this name and family; either may be null. */
    public String dockerImage(String imageName, String family) {
        Optional<Entry> entry = match(imageName, family);
        if (entry.isPresent()) { return entry.get().dockerImage(); }
        String fallback = config.services().compute().defaultImage();
        LOG.warnf("No Docker image mapped for Compute image name=%s family=%s; using %s", imageName, family, fallback);
        return fallback;
    }

    /** Whether an image with this name and family runs cloud-init; an unmapped image does not. */
    public CloudInit cloudInit(String imageName, String family) {
        return match(imageName, family).map(Entry::cloudInit).orElse(CloudInit.NONE);
    }

    /** Whether an image with this name and family ships Docker; an unmapped image does not. */
    public boolean docker(String imageName, String family) {
        return match(imageName, family).map(Entry::docker).orElse(false);
    }

    private Optional<Entry> match(String imageName, String family) {
        for (Entry entry : entries()) {
            if (family != null && family.equals(entry.family())) { return Optional.of(entry); }
        }
        if (imageName != null) {
            for (Entry entry : entries()) {
                for (String prefix : entry.prefixes()) {
                    if (imageName.startsWith(prefix)) { return Optional.of(entry); }
                }
            }
        }
        return Optional.empty();
    }

    private List<Entry> entries() {
        List<Entry> loaded = entries;
        if (loaded == null) {
            loaded = load();
            entries = loaded;
        }
        return loaded;
    }

    private List<Entry> load() {
        try {
            JsonNode root;
            Optional<String> custom = config.services().compute().imageCatalogPath().filter(p -> !p.isBlank());
            if (custom.isPresent()) {
                root = CoreJackson.jsonMapper().readTree(Files.readAllBytes(Path.of(custom.get())));
            } else {
                try (InputStream in = Thread.currentThread().getContextClassLoader().getResourceAsStream(BUNDLED)) {
                    if (in == null) { throw new IOException(BUNDLED + " is missing"); }
                    root = CoreJackson.jsonMapper().readTree(in);
                }
            }
            return parse(root);
        } catch ( IOException | RuntimeException e) {
            LOG.warnf("Could not load the Compute image catalog, every image runs the default image: %s", e.getMessage());
            return List.of();
        }
    }

    static List<Entry> parse(JsonNode root) {
        List<Entry> result = new ArrayList<>();
        for (JsonNode image : root.path("images")) {
            List<String> prefixes = new ArrayList<>();
            image.path("prefixes").forEach(p -> prefixes.add(JsonNodes.text(p)));
            String family = JsonNodes.text(image.path("family"), null);
            String dockerImage = JsonNodes.text(image.path("dockerImage"), null);
            if (dockerImage == null || dockerImage.isBlank()) {
                throw new IllegalArgumentException("Image catalog entry without dockerImage: " + image);
            }
            String cloudInit = JsonNodes.text(image.path("cloudInit"), "");
            CloudInit mode = switch (cloudInit) {
                case "" -> CloudInit.NONE;
                case "per-instance" -> CloudInit.PER_INSTANCE;
                case "every-boot" -> CloudInit.EVERY_BOOT;
                default -> throw new IllegalArgumentException("Image catalog entry with cloudInit other than "
                        + "per-instance or every-boot: " + image);
            };
            result.add(new Entry(family, List.copyOf(prefixes), dockerImage, mode,
                    image.path("docker").asBoolean(false)));
        }
        return List.copyOf(result);
    }
}
