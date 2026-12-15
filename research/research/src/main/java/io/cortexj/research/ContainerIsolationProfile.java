package io.cortexj.research;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Container isolation profiles for untrusted research experiments (ADR-028, #180, #232).
 *
 * <p>Translates declarative isolation policies into least-privilege OCI/Docker
 * CLI arguments: non-root UID, dropped Linux capabilities, read-only rootfs,
 * {@code no-new-privileges}, bounded memory/CPU/PIDs, and optional
 * {@code --network=none}.</p>
 */
public final class ContainerIsolationProfile {

    public enum Tier {
        /** Air-gapped: no network, read-only rootfs, all caps dropped, strict resource caps. */
        STRICT,
        /** Standard sandbox: no network, read-only rootfs, larger compute quota. */
        STANDARD,
        /** Controlled egress: bridge network allowed (explicit opt-in), still non-root & cap-drop ALL. */
        NETWORK_RESTRICTED
    }

    private final Tier tier;
    private final boolean networkDisabled;
    private final boolean readOnlyRootFs;
    private final String runAsUser;
    private final long memoryLimitMb;
    private final double cpuLimit;
    private final int pidsLimit;

    public ContainerIsolationProfile(Tier tier,
                                     boolean networkDisabled,
                                     boolean readOnlyRootFs,
                                     String runAsUser,
                                     long memoryLimitMb,
                                     double cpuLimit,
                                     int pidsLimit) {
        if (tier == null) {
            throw new IllegalArgumentException("tier must not be null");
        }
        if (runAsUser == null || runAsUser.trim().isEmpty() || "0".equals(runAsUser.trim())
                || "root".equalsIgnoreCase(runAsUser.trim()) || runAsUser.trim().startsWith("0:")) {
            throw new IllegalArgumentException("ADR-028 forbids running untrusted experiments as root");
        }
        if (memoryLimitMb < 64 || cpuLimit <= 0.0 || pidsLimit < 16) {
            throw new IllegalArgumentException("resource limits must be positive and bounded");
        }
        this.tier = tier;
        this.networkDisabled = networkDisabled;
        this.readOnlyRootFs = readOnlyRootFs;
        this.runAsUser = runAsUser.trim();
        this.memoryLimitMb = memoryLimitMb;
        this.cpuLimit = cpuLimit;
        this.pidsLimit = pidsLimit;
    }

    public static ContainerIsolationProfile strict() {
        return new ContainerIsolationProfile(Tier.STRICT, true, true, "65534:65534", 2048, 2.0, 128);
    }

    public static ContainerIsolationProfile standard() {
        return new ContainerIsolationProfile(Tier.STANDARD, true, true, "1000:1000", 8192, 4.0, 256);
    }

    public static ContainerIsolationProfile networkRestricted() {
        return new ContainerIsolationProfile(Tier.NETWORK_RESTRICTED, false, true, "1000:1000", 4096, 2.0, 256);
    }

    public Tier tier() {
        return tier;
    }

    public boolean networkDisabled() {
        return networkDisabled;
    }

    public boolean readOnlyRootFs() {
        return readOnlyRootFs;
    }

    public String runAsUser() {
        return runAsUser;
    }

    public long memoryLimitMb() {
        return memoryLimitMb;
    }

    public double cpuLimit() {
        return cpuLimit;
    }

    public int pidsLimit() {
        return pidsLimit;
    }

    /**
     * Builds the complete OCI/Docker invocation argument list enforcing this
     * profile for {@code image} and {@code command}.
     */
    public List<String> toDockerArgs(String image, List<String> command) {
        if (image == null || image.trim().isEmpty()) {
            throw new IllegalArgumentException("container image must not be blank");
        }
        List<String> args = new ArrayList<>();
        args.add("docker");
        args.add("run");
        args.add("--rm");
        args.add("--cap-drop=ALL");
        args.add("--security-opt=no-new-privileges:true");
        args.add("--user=" + runAsUser);
        if (networkDisabled) {
            args.add("--network=none");
        }
        if (readOnlyRootFs) {
            args.add("--read-only");
            args.add("--tmpfs=/tmp:rw,noexec,nosuid,size=256m");
        }
        args.add("--memory=" + memoryLimitMb + "m");
        args.add("--cpus=" + cpuLimit);
        args.add("--pids-limit=" + pidsLimit);
        args.add(image.trim());
        if (command != null) {
            args.addAll(command);
        }
        return Collections.unmodifiableList(args);
    }
}
