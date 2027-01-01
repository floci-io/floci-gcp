package io.floci.gcp.core.common.docker;

import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.LogConfig;
import com.github.dockerjava.api.model.Mount;

import java.util.List;
import java.util.Map;

/**
 * Immutable specification for a Docker container to be created.
 * Use {@link ContainerBuilder} to construct instances of this record.
 *
 * <p>Shared code: other Floci emulators have their own copy. Replace this one when floci-core has it, see
 * <a href="https://github.com/floci-io/floci-core/issues/48">floci-core#48</a>.
 *
 * @param image Docker image name (required)
 * @param name Container name (optional, Docker generates one if null)
 * @param env Environment variables as "KEY=value" strings
 * @param cmd Command to run (overrides image CMD)
 * @param entrypoint Entrypoint to use (overrides image ENTRYPOINT)
 * @param memoryBytes Memory limit in bytes (null = no limit)
 * @param portBindings Map of container port to host port (0 = dynamic allocation)
 * @param exposedPorts Ports to expose (required for port bindings)
 * @param networkMode Docker network name or mode (null = default bridge)
 * @param mounts Volume mounts (named volumes, bind mounts, tmpfs)
 * @param binds Legacy bind mounts (prefer mounts for new code)
 * @param extraHosts Extra /etc/hosts entries as "hostname:ip" strings
 * @param labels Container labels merged over the default floci-gcp labels
 * @param logConfig Docker log driver configuration (null = daemon default)
 * @param hostName Container hostname (null = Docker's default)
 * @param capAdd Linux capabilities added to the container
 * @param init Whether Docker runs its own init as PID 1 (null = the daemon's default)
 * @param devices Host devices the container gets (Docker {@code --device})
 * @param unmaskedSystemPaths Whether nothing under /proc and /sys is masked or read-only
 *                            (Docker {@code --security-opt systempaths=unconfined})
 * @param privileged Whether to run the container in privileged mode (required for k3s)
 * @param cgroupnsMode Docker cgroup namespace mode (for example, "host")
 * @param dnsServers DNS server IPs to inject into the container (e.g. floci-gcp's embedded DNS)
 * @param workingDir Working directory inside the container (overrides image WORKDIR)
 * @param user User the container process runs as, formatted "uid[:gid]" (null = image USER)
 * @param groupAdd Supplementary group IDs added to the container process
 * @param loopbackPorts Container ports from {@code portBindings} whose host binding is restricted
 *                      to {@code 127.0.0.1}, for management APIs only the emulator should reach
 * @param nanoCpus CPU limit in units of 1e-9 CPUs (null = no limit)
 * @param securityOpts Docker security options (for example, "seccomp=unconfined")
 * @param restartPolicy Docker restart policy name: {@code always}, {@code on-failure} or {@code no} (null = Docker's default)
 * @param tty Whether to allocate a pseudo-TTY
 * @param stdinOpen Whether to keep STDIN open
 */
public record ContainerSpec(
        String image,
        String name,
        List<String> env,
        List<String> cmd,
        List<String> entrypoint,
        Long memoryBytes,
        Map<Integer, Integer> portBindings,
        List<Integer> exposedPorts,
        String networkMode,
        List<Mount> mounts,
        List<Bind> binds,
        List<String> extraHosts,
        Map<String, String> labels,
        LogConfig logConfig,
        boolean privileged,
        String cgroupnsMode,
        List<String> dnsServers,
        String workingDir,
        String user,
        List<String> groupAdd,
        List<Integer> loopbackPorts,
        Long nanoCpus,
        List<String> securityOpts,
        String restartPolicy,
        boolean tty,
        boolean stdinOpen,
        List<String> capAdd,
        String hostName,
        Boolean init,
        List<String> devices,
        boolean unmaskedSystemPaths
) {
    public ContainerSpec(String image) {
        this(image, null, List.of(), null, null, null, Map.of(), List.of(), null, List.of(), List.of(), List.of(), Map.of(), null, false, null, List.of(), null, null, List.of());
    }

    /** Every published port bound on all host interfaces, as before {@code loopbackPorts} existed. */
    public ContainerSpec(String image, String name, List<String> env, List<String> cmd, List<String> entrypoint,
                         Long memoryBytes, Map<Integer, Integer> portBindings, List<Integer> exposedPorts,
                         String networkMode, List<Mount> mounts, List<Bind> binds, List<String> extraHosts,
                         Map<String, String> labels, LogConfig logConfig, boolean privileged, String cgroupnsMode,
                         List<String> dnsServers, String workingDir, String user, List<String> groupAdd) {
        this(image, name, env, cmd, entrypoint, memoryBytes, portBindings, exposedPorts, networkMode, mounts, binds,
                extraHosts, labels, logConfig, privileged, cgroupnsMode, dnsServers, workingDir, user, groupAdd,
                List.of(), null, List.of());
    }

    /** No restart policy, TTY or open STDIN, as before those existed. */
    public ContainerSpec(String image, String name, List<String> env, List<String> cmd, List<String> entrypoint,
                         Long memoryBytes, Map<Integer, Integer> portBindings, List<Integer> exposedPorts,
                         String networkMode, List<Mount> mounts, List<Bind> binds, List<String> extraHosts,
                         Map<String, String> labels, LogConfig logConfig, boolean privileged, String cgroupnsMode,
                         List<String> dnsServers, String workingDir, String user, List<String> groupAdd,
                         List<Integer> loopbackPorts, Long nanoCpus, List<String> securityOpts) {
        this(image, name, env, cmd, entrypoint, memoryBytes, portBindings, exposedPorts, networkMode, mounts, binds,
                extraHosts, labels, logConfig, privileged, cgroupnsMode, dnsServers, workingDir, user, groupAdd,
                loopbackPorts, nanoCpus, securityOpts, null, false, false, List.of(), null, null, List.of(), false);
    }

    public boolean hasPortBindings() {
        return portBindings != null && !portBindings.isEmpty();
    }

    public boolean hasMemoryLimit() {
        return memoryBytes != null && memoryBytes > 0;
    }

    public boolean hasCpuLimit() {
        return nanoCpus != null && nanoCpus > 0;
    }

    public boolean hasLogConfig() {
        return logConfig != null;
    }
}
