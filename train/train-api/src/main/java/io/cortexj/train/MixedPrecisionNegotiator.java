package io.cortexj.train;

import java.util.Set;

/**
 * Explicit mixed-precision negotiation (DoD §155.9, #221).
 *
 * <p>Precision is never downgraded silently: if the requested precision is not
 * supported by the target hardware, negotiation either records an explicit
 * fallback to {@link MixedPrecisionPolicy.Precision#F32} when
 * {@link MixedPrecisionPolicy#fallbackAllowed()} is {@code true}, or fails
 * fast with {@link UnsupportedOperationException}.</p>
 */
public final class MixedPrecisionNegotiator {

    private MixedPrecisionNegotiator() {
    }

    public static final class NegotiatedPrecision {
        private final MixedPrecisionPolicy.Precision effective;
        private final boolean usedFallback;
        private final String reason;

        public NegotiatedPrecision(MixedPrecisionPolicy.Precision effective,
                                   boolean usedFallback,
                                   String reason) {
            this.effective = effective;
            this.usedFallback = usedFallback;
            this.reason = reason == null ? "" : reason;
        }

        public MixedPrecisionPolicy.Precision effective() {
            return effective;
        }

        public boolean usedFallback() {
            return usedFallback;
        }

        public String reason() {
            return reason;
        }
    }

    public static NegotiatedPrecision negotiate(MixedPrecisionPolicy policy,
                                                Set<MixedPrecisionPolicy.Precision> hardwareSupported) {
        if (policy == null || hardwareSupported == null || hardwareSupported.isEmpty()) {
            throw new IllegalArgumentException("policy and hardwareSupported must not be null or empty");
        }
        MixedPrecisionPolicy.Precision requested = policy.requested();
        if (requested == null) {
            throw new IllegalArgumentException("requested precision is required");
        }
        if (hardwareSupported.contains(requested)) {
            return new NegotiatedPrecision(requested, false,
                    "Requested precision " + requested + " natively supported");
        }
        if (policy.fallbackAllowed() && hardwareSupported.contains(MixedPrecisionPolicy.Precision.F32)) {
            return new NegotiatedPrecision(MixedPrecisionPolicy.Precision.F32, true,
                    "Fallback from " + requested + " to F32 allowed by policy " + policy.id());
        }
        throw new UnsupportedOperationException("Requested precision " + requested
                + " is not supported by hardware (" + hardwareSupported
                + ") and F32 fallback is unavailable or disabled. Change policy " + policy.id());
    }
}
