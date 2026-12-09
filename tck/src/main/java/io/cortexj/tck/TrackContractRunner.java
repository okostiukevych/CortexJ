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
        return Collections.unmodifiableList(providers);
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
