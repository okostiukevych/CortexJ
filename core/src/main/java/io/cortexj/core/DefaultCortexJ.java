package io.cortexj.core;

import io.cortexj.CortexJ;
import io.cortexj.CortexJBuilder;
import io.cortexj.diagnostics.Support;
import io.cortexj.diagnostics.SupportReport;
import io.cortexj.hardware.EnvironmentProfile;
import io.cortexj.hardware.HardwareProfile;
import io.cortexj.model.ModelHandle;
import io.cortexj.model.ModelReference;
import io.cortexj.observability.PlatformEvent;
import io.cortexj.planner.ExecutionPlan;
import io.cortexj.planner.ExecutionRequest;
import io.cortexj.planner.Planner;
import io.cortexj.runtime.RuntimeDescriptor;
import io.cortexj.spi.platform.PlatformModule;
import io.cortexj.spi.repository.ModelRepositoryProvider;
import io.cortexj.spi.repository.ResolutionContext;
import io.cortexj.spi.repository.TokenSupplier;
import io.cortexj.spi.runtime.RuntimeProvider;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

public final class DefaultCortexJ implements CortexJ {

    private static final java.util.logging.Logger LOG =
            java.util.logging.Logger.getLogger(DefaultCortexJ.class.getName());

    private final Configuration resolvedConfiguration;
    private final ResolutionContext resolutionContext;
    private final EnvironmentSnapshot snapshot;
    private final PlatformModule platformModule;
    private final io.cortexj.core.EventBus events;
    private final List<RuntimeProvider> runtimeProviders;
    private final List<ModelRepositoryProvider> repositoryProviders;
    private final List<io.cortexj.spi.conversion.ModelConverter> converters;
    private final io.cortexj.cache.CacheStorage cache;
    private final java.util.concurrent.atomic.AtomicBoolean platformClosed =
            new java.util.concurrent.atomic.AtomicBoolean();
    private final io.cortexj.core.download.DownloadManager downloadManager;
    private final io.cortexj.planner.internal.DefaultExecutionPlanner planner;
    private final io.cortexj.core.DefaultModels models;
    private final ExecutorService ioExecutor;
    private final boolean ownsExecutor;
    private final ExecutorService asyncExecutor;
    private final ExecutorService downloadExecutor;
    // audit 2026-10-07 (#146): long native loads run here, short downloads
    // stay on downloadExecutor - a stuck multi-minute load must not starve
    // queued downloads (or vice versa) into RejectedExecutionException
    private final ExecutorService loadExecutor;
    private final Thread shutdownHook;

    DefaultCortexJ(CortexJBuilder configuration) {
        EventBus eventsCandidate = null;
        ExecutorService ioExecutorCandidate = null;
        boolean ownsExecutorCandidate = false;
        ExecutorService asyncExecutorCandidate = null;
        java.util.concurrent.ThreadPoolExecutor downloadExecutorCandidate = null;
        java.util.concurrent.ThreadPoolExecutor loadExecutorCandidate = null;
        try {
            this.snapshot = EnvironmentSnapshot.probe();
            PlatformModuleSelector.validateStarters(snapshot);
            this.platformModule = PlatformModuleSelector.select(snapshot);
            eventsCandidate = new EventBus(configuration.eventListeners(), configuration.isAsyncEventDelivery());
            this.events = eventsCandidate;

            this.runtimeProviders = SpiRegistries.loadSorted(RuntimeProvider.class,
                    new SpiRegistries.IdAccessor<RuntimeProvider>() {
                        public String idOf(RuntimeProvider provider) {
                            return provider.id().value();
                        }
                    }, configuration.runtimeProviders());

            this.repositoryProviders = SpiRegistries.loadSorted(ModelRepositoryProvider.class,
                    new SpiRegistries.IdAccessor<ModelRepositoryProvider>() {
                        public String idOf(ModelRepositoryProvider provider) {
                            return provider.id().value();
                        }
                    }, configuration.repositoryProviders());

            this.converters = SpiRegistries.loadSorted(io.cortexj.spi.conversion.ModelConverter.class,
                    new SpiRegistries.IdAccessor<io.cortexj.spi.conversion.ModelConverter>() {
                        public String idOf(io.cortexj.spi.conversion.ModelConverter converter) {
                            return converter.id().value();
                        }
                    }, configuration.converters());

            Configuration resolved = Configuration.from(configuration, snapshot);
            long cacheCap = io.cortexj.cache.CacheStorage.DEFAULT_MAX_SIZE_BYTES;
            if (resolved.memoryLimitBytes != null && resolved.memoryLimitBytes > 0L) {
                long capCeiling = io.cortexj.cache.CacheStorage.DEFAULT_MAX_SIZE_BYTES * 4L;
                long scaled = resolved.memoryLimitBytes > capCeiling / 4L
                        ? capCeiling
                        : resolved.memoryLimitBytes * 4L;
                cacheCap = scaled;
            }
            this.cache = new io.cortexj.cache.CacheStorage(
                    resolved.workingDirectory.resolve("cache"), cacheCap);
            this.cache.setEventListener(events.asListener());

            if (configuration.executor() != null) {
                ioExecutorCandidate = configuration.executor();
                ownsExecutorCandidate = false;
                this.ownsExecutor = false;
            } else {
                ioExecutorCandidate = platformModule.createIoExecutor();
                ownsExecutorCandidate = true;
                this.ownsExecutor = true;
            }
            int asyncWidth = positiveIntProperty("cortexj.async.width",
                    Math.max(2, Runtime.getRuntime().availableProcessors()));
            int asyncQueue = positiveIntProperty("cortexj.async.queue", 256);
            java.util.concurrent.ThreadPoolExecutor asyncCandidate =
                    new java.util.concurrent.ThreadPoolExecutor(
                            asyncWidth, asyncWidth, 60L, java.util.concurrent.TimeUnit.SECONDS,
                            new java.util.concurrent.LinkedBlockingQueue<Runnable>(asyncQueue),
                            io.cortexj.spi.platform.PlatformModule.daemonThreadFactory("cortexj-async"),
                            new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
            asyncCandidate.allowCoreThreadTimeOut(true);
            asyncExecutorCandidate = asyncCandidate;
            int downloadWidth = positiveIntProperty("cortexj.download.width",
                    Math.max(4, Runtime.getRuntime().availableProcessors()));
            int downloadQueue = positiveIntProperty("cortexj.download.queue", 64);
            downloadExecutorCandidate = new java.util.concurrent.ThreadPoolExecutor(
                    downloadWidth, downloadWidth, 60L, java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.LinkedBlockingQueue<Runnable>(downloadQueue),
                    io.cortexj.spi.platform.PlatformModule.daemonThreadFactory("cortexj-download"),
                    new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
            downloadExecutorCandidate.allowCoreThreadTimeOut(true);
            // audit 2026-10-07 (#146): loads are few and heavy (minutes of
            // native init) - a narrower pool than downloads, same fail-fast
            // bounded-queue contract
            int loadWidth = positiveIntProperty("cortexj.load.width",
                    Math.max(2, Runtime.getRuntime().availableProcessors()));
            int loadQueue = positiveIntProperty("cortexj.load.queue", 64);
            loadExecutorCandidate = new java.util.concurrent.ThreadPoolExecutor(
                    loadWidth, loadWidth, 60L, java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.LinkedBlockingQueue<Runnable>(loadQueue),
                    io.cortexj.spi.platform.PlatformModule.daemonThreadFactory("cortexj-load"),
                    new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
            loadExecutorCandidate.allowCoreThreadTimeOut(true);
            this.ioExecutor = ioExecutorCandidate;
            this.asyncExecutor = asyncExecutorCandidate;
            this.downloadExecutor = downloadExecutorCandidate;
            this.loadExecutor = loadExecutorCandidate;

            this.downloadManager = new io.cortexj.core.download.DownloadManager(events,
                    resolved.proxyHost, resolved.proxyPort);

            io.cortexj.spi.policy.PlanningContext.CacheLookup cacheLookup = new io.cortexj.spi.policy.PlanningContext.CacheLookup() {
                @Override
                public boolean isCached(String repositoryId, String revision, String artifactId, String checksum) {
                    return cache.contains(repositoryId, revision, artifactId);
                }

                @Override
                public java.nio.file.Path cachedArtifactPath(String repositoryId, String revision,
                                                             String artifactId, String checksum) {
                    java.nio.file.Path path = cache.artifactPath(repositoryId, revision, artifactId);
                    return java.nio.file.Files.isRegularFile(path) ? path : null;
                }
            };

            java.util.List<io.cortexj.spi.policy.ExecutionPolicy> policies =
                    new java.util.ArrayList<io.cortexj.spi.policy.ExecutionPolicy>(
                            configuration.executionPolicies());
            io.cortexj.planner.policy.EnterpriseRuntimePolicy enterprisePolicy =
                    loadEnterprisePolicy(resolved.workingDirectory);
            if (enterprisePolicy != null) {
                policies.add(enterprisePolicy);
                LOG.info("cortexj: enterprise runtime policy applied from "
                        + enterprisePolicyFile(resolved.workingDirectory));
            }

            this.planner = new io.cortexj.planner.internal.DefaultExecutionPlanner(
                    new io.cortexj.planner.internal.PlannerInputs(
                            runtimeProviders,
                            repositoryProviders,
                            converters,
                            policies,
                            new io.cortexj.model.artifact.ArtifactInspectorRegistry(),
                            snapshot.environment,
                            snapshot.hardware,
                            cacheLookup,
                            configuration.tokenSupplier() == null
                                    ? io.cortexj.spi.repository.TokenSupplier.none()
                                    : configuration.tokenSupplier(),
                            ioExecutorCandidate,
                            events.asListener(),
                            resolved.offline,
                            resolved.remoteRuntimeAllowed,
                            CortexJInfo.VERSION,
                            resolved.memoryLimitBytes == null ? 0L : resolved.memoryLimitBytes,
                            resolved.runtimeConfiguration(),
                            loadBenchmarkHints(resolved.workingDirectory),
                            resolved.trustPolicy));

            this.models = new DefaultModels(this);
            this.resolvedConfiguration = resolved;
            this.resolutionContext = ResolutionContext.create(resolved.offline,
                    configuration.tokenSupplier(), ioExecutorCandidate, events.asListener());
            events.info(PlatformEvent.Type.PLATFORM_STARTED,
                    "CortexJ started on Java " + snapshot.environment.jvmFeatureVersion()
                            + " with " + runtimeProviders.size() + " runtime provider(s)");
            // audit #114: the shutdown hook is registered only after every field is
            // assigned, so a JVM exit mid-construction can never call close() on a
            // half-built platform
            if (configuration.isShutdownHook()) {
                Thread hook = new java.lang.Thread(new Runnable() {
                    @Override
                    public void run() {
                        close();
                    }
                }, "cortexj-shutdown");
                Runtime.getRuntime().addShutdownHook(hook);
                this.shutdownHook = hook;
            } else {
                this.shutdownHook = null;
            }
        } catch (Throwable failure) {
            if (eventsCandidate != null) {
                try {
                    eventsCandidate.close();
                } catch (Throwable ignored) {
                }
            }
            if (ownsExecutorCandidate) {
                shutdownExecutor(ioExecutorCandidate);
            }
            shutdownExecutor(asyncExecutorCandidate);
            shutdownExecutor(downloadExecutorCandidate);
            shutdownExecutor(loadExecutorCandidate);
            throw failure;
        }
    }

    List<io.cortexj.spi.conversion.ModelConverter> converters() {
        return converters;
    }

    Configuration config() {
        return resolvedConfiguration;
    }

    EnvironmentSnapshot snapshot() {
        return snapshot;
    }

    EventBus events() {
        return events;
    }

    io.cortexj.cache.CacheStorage cache() {
        return cache;
    }

    io.cortexj.core.download.DownloadManager downloads() {
        return downloadManager;
    }

    ExecutorService executor() {
        return ioExecutor;
    }

    ExecutorService asyncExecutor() {
        return asyncExecutor;
    }

    ExecutorService downloadExecutor() {
        return downloadExecutor;
    }

    ExecutorService loadExecutor() {
        return loadExecutor;
    }

    List<RuntimeProvider> runtimeProviders() {
        return runtimeProviders;
    }

    @Override
    public io.cortexj.Models models() {
        return models;
    }

    @Override
    public Planner planner() {
        return new Planner() {
            @Override
            public ExecutionPlan plan(ExecutionRequest request) {
                return planner.plan(request);
            }
        };
    }

    @Override
    public Support support() {
        return new Support() {
            @Override
            public SupportReport inspect(ModelReference reference) {
                return planner.inspect(ExecutionRequest.forModel(reference));
            }

            @Override
            public SupportReport inspect(ExecutionRequest request) {
                return planner.inspect(request);
            }
        };
    }

    @Override
    public EnvironmentProfile environment() {
        return snapshot.environment;
    }

    @Override
    public HardwareProfile hardware() {
        return snapshot.hardware;
    }

    @Override
    public List<RuntimeDescriptor> runtimes() {
        List<RuntimeDescriptor> descriptors = new ArrayList<RuntimeDescriptor>();
        for (RuntimeProvider provider : runtimeProviders) {
            descriptors.add(provider.descriptor());
        }
        return descriptors;
    }

    @Override
    public java.util.List<io.cortexj.runtime.RuntimeHealthReport> runtimeHealth() {
        planner.invalidateProbeCache();
        java.util.List<io.cortexj.runtime.RuntimeHealthReport> reports =
                new ArrayList<io.cortexj.runtime.RuntimeHealthReport>();
        for (RuntimeProvider provider : runtimeProviders) {
            io.cortexj.spi.runtime.RuntimeProbeResult result;
            try {
                result = planner.probeShared(provider);
            } catch (RuntimeException probeFailure) {
                result = io.cortexj.spi.runtime.RuntimeProbeResult.unavailable(
                        "probe failed: " + probeFailure.getMessage());
            }
            reports.add(new io.cortexj.runtime.RuntimeHealthReport(
                    provider.id(), result.health(), result.message()));
        }
        return reports;
    }

    @Override
    public String platformModule() {
        return platformModule.name();
    }

    ResolutionContext resolutionContext() {
        return resolutionContext;
    }

    @Override
    public void close() {
        if (!platformClosed.compareAndSet(false, true)) {
            return;
        }
        if (shutdownHook != null) {
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
            } catch (IllegalStateException | SecurityException ignored) {
                // JVM shutdown is already in progress or security manager denied removal
            }
        }
        try {
            models.closeAll();
            // audit 2026-10-08: close providers that hold processes - an
            // isolated worker child (or any AutoCloseable provider) used to
            // survive platform.close() and outlive the JVM
            closeProviders();
            events.info(PlatformEvent.Type.PLATFORM_CLOSED, "CortexJ shutting down");
        } finally {
            events.close();
            shutdownExecutor(ownsExecutor ? ioExecutor : null);
            shutdownExecutor(asyncExecutor);
            shutdownExecutor(downloadExecutor);
            shutdownExecutor(loadExecutor);
        }
    }

    private void closeProviders() {
        for (RuntimeProvider provider : runtimeProviders) {
            if (provider instanceof AutoCloseable) {
                try {
                    ((AutoCloseable) provider).close();
                } catch (Throwable providerCloseFailure) {
                    LOG.log(java.util.logging.Level.FINE,
                            "runtime provider close failed; continuing",
                            providerCloseFailure);
                }
            }
        }
    }

    private static io.cortexj.planner.benchmark.BenchmarkHints loadBenchmarkHints(
            java.nio.file.Path workingDirectory) {
        String explicit = System.getProperty(io.cortexj.planner.benchmark.BenchmarkHints.SYSPROP);
        java.nio.file.Path file = explicit != null && !explicit.trim().isEmpty()
                ? java.nio.file.Paths.get(explicit.trim())
                : workingDirectory.resolve(io.cortexj.planner.benchmark.BenchmarkHints.FILE_NAME);
        if (!java.nio.file.Files.isRegularFile(file)) {
            return io.cortexj.planner.benchmark.BenchmarkHints.empty();
        }
        try {
            io.cortexj.planner.benchmark.BenchmarkHints hints =
                    io.cortexj.planner.benchmark.BenchmarkHints.fromFile(file);
            if (!hints.warnings().isEmpty()) {
                LOG.warning("cortexj: benchmark hints file " + file
                        + " has ignored entries: " + hints.warnings());
            }
            return hints;
        } catch (java.io.IOException unreadable) {
            LOG.warning("cortexj: benchmark hints file " + file
                    + " could not be read and was NOT applied: " + unreadable);
            return io.cortexj.planner.benchmark.BenchmarkHints.empty();
        }
    }

    private static java.nio.file.Path enterprisePolicyFile(java.nio.file.Path workingDirectory) {
        String explicit = System.getProperty(io.cortexj.planner.policy.EnterpriseRuntimePolicy.SYSPROP);
        if (explicit != null && !explicit.trim().isEmpty()) {
            return java.nio.file.Paths.get(explicit.trim());
        }
        return workingDirectory.resolve(io.cortexj.planner.policy.EnterpriseRuntimePolicy.FILE_NAME);
    }

    private static io.cortexj.planner.policy.EnterpriseRuntimePolicy loadEnterprisePolicy(
            java.nio.file.Path workingDirectory) {
        java.nio.file.Path file = enterprisePolicyFile(workingDirectory);
        if (!java.nio.file.Files.isRegularFile(file)) {
            return null;
        }
        try {
            io.cortexj.planner.policy.EnterpriseRuntimePolicy policy =
                    io.cortexj.planner.policy.EnterpriseRuntimePolicy.fromFile(file);
            if (!policy.isRestrictive()) {
                LOG.warning("cortexj: enterprise runtime policy file " + file
                        + " is present but declares no restrictions; ignoring it");
                return null;
            }
            return policy;
        } catch (java.io.IOException unreadable) {
            // audit #100: a present-but-unreadable policy file fails closed - a
            // sabotaged or corrupted policy must never silently disable the
            // restrictions it declares
            throw new io.cortexj.error.ConfigurationException(io.cortexj.ErrorCode.CONF_INVALID,
                    "Enterprise runtime policy file " + file
                            + " exists but could not be read and was NOT applied: " + unreadable,
                    "Fix the file permissions or syntax, or remove the file to start without a policy.",
                    unreadable);
        }
    }

    private static int positiveIntProperty(String key, int fallback) {
        String raw = System.getProperty(key);
        if (raw == null || raw.trim().isEmpty()) {
            return fallback;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            return parsed > 0 ? parsed : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static void shutdownExecutor(ExecutorService executor) {
        if (executor == null) {
            return;
        }
        executor.shutdown();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
