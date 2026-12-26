package io.cortexj.tck;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.ServiceLoader;

/**
 * Shared discovery and assertion harness for CortexJ platform-track SPI TCK
 * contracts (DataSource, ExperimentStore, TensorBackend, TrainingBackend).
 *
 * <p>Kept free of track-specific dependencies to preserve ADR-016 track
 * boundaries and Java 8 baseline compatibility.</p>
 */
public final class TrackContractRunner {

    private TrackContractRunner() {
    }

    /**
     * Discovers all registered SPI providers for {@code spiClass} via
     * {@link ServiceLoader} in deterministic iteration order.
     */
    public static <T> List<T> discoverProviders(Class<T> spiClass) {
        if (spiClass == null) {
            throw new IllegalArgumentException("spiClass must not be null");
        }
        List<T> providers = new ArrayList<T>();
        for (T provider : ServiceLoader.load(spiClass)) {
            providers.add(provider);
        }
        providers.sort(java.util.Comparator.comparing(provider -> provider.getClass().getName()));
        return Collections.unmodifiableList(providers);
    }

    @FunctionalInterface
    public interface Contract<T> {
        void verify(T provider) throws Exception;
    }

    /** A missing service descriptor must never turn a contract suite green. */
    public static <T> void verifyAll(Class<T> spiClass, Contract<? super T> contract) throws Exception {
        List<T> providers = discoverProviders(spiClass);
        if (providers.isEmpty()) {
            throw new AssertionError("No registered providers for " + spiClass.getName());
        }
        for (T provider : providers) {
            try {
                contract.verify(provider);
            } catch (Exception | AssertionError failure) {
                throw new AssertionError("Contract failed for " + provider.getClass().getName(), failure);
            }
        }
    }

    /**
     * Verifies that at least one implementation of {@code spiClass} matching
     * {@code expectedImplementation} is registered via {@link ServiceLoader}.
     */
    public static <T> boolean isRegistered(Class<T> spiClass, Class<? extends T> expectedImplementation) {
        if (expectedImplementation == null) {
            return false;
        }
        for (T provider : discoverProviders(spiClass)) {
            if (expectedImplementation.isInstance(provider)) {
                return true;
            }
        }
        return false;
    }
}
