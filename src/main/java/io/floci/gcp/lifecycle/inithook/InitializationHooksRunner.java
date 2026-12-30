package io.floci.gcp.lifecycle.inithook;

import io.floci.core.lifecycle.InitLifecycleState;
import io.floci.core.lifecycle.InitializationHook;
import io.floci.gcp.config.EmulatorConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.File;
import java.io.FilenameFilter;
import java.io.IOException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Shared code: floci-core has this class too. Replace this copy once {@code floci-core.version} includes it, see
 * <a href="https://github.com/floci-io/floci-gcp/issues/1101">#1101</a>.
 */
@ApplicationScoped
public class InitializationHooksRunner {

    private static final Logger LOG = Logger.getLogger(InitializationHooksRunner.class);

    private static final FilenameFilter SCRIPT_FILTER =
            (ignored, name) -> name.endsWith(".sh") || name.endsWith(".py");

    private final HookScriptExecutor executor;
    private final InitLifecycleState state;
    private final String root;

    @Inject
    public InitializationHooksRunner(HookScriptExecutor executor, InitLifecycleState state, EmulatorConfig config) {
        this.executor = executor;
        this.state = state;
        this.root = InitializationHook.root(config.initHooks());
    }

    public boolean hasHooks(InitializationHook hook) {
        return !mergedScripts(hook).isEmpty();
    }

    public void run(InitializationHook hook) throws IOException, InterruptedException {
        List<File> scripts = mergedScripts(hook);
        for (File script : scripts) {
            LOG.infov("Executing {0} hook: {1}", hook.getName(), script.getAbsolutePath());
            try {
                executor.run(script);
                state.addScript(hook, script.getAbsolutePath(), "successful", 0);
            } catch (IllegalStateException e) {
                state.addScript(hook, script.getAbsolutePath(), "error", parseExitCode(e));
                throw e;
            }
        }
    }

    private List<File> mergedScripts(InitializationHook hook) {
        Map<String, File> merged = new LinkedHashMap<>();
        for (File dir : hook.getPrimaryPaths(root)) {
            collectScripts(dir, merged);
        }
        for (File dir : hook.getCompatPaths()) {
            collectScripts(dir, merged);
        }
        return merged.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(Map.Entry::getValue)
                .toList();
    }

    private static void collectScripts(File dir, Map<String, File> target) {
        if (!dir.isDirectory()) return;
        File[] scripts = dir.listFiles(SCRIPT_FILTER);
        if (scripts == null) return;
        for (File script : scripts) {
            target.putIfAbsent(script.getName(), script);
        }
    }

    private static int parseExitCode(IllegalStateException e) {
        String msg = e.getMessage();
        if (msg != null && msg.contains("exited with code ")) {
            try {
                return Integer.parseInt(msg.substring(msg.lastIndexOf(' ') + 1));
            } catch (NumberFormatException ignored) {}
        }
        return 1;
    }
}
