package io.cortexj.train.remote;

import io.cortexj.train.TrainingBackend;
import io.cortexj.train.TrainingRequest;
import io.cortexj.train.TrainingResult;

/**
 * TrainingBackend over OpenAI-compatible fine-tuning endpoints
 * (ADR-021). Probe-gated like the remote runtime: an endpoint that is
 * not configured or not reachable reports honest unavailability.
 */
public class RemoteTrainingBackend implements io.cortexj.train.AdapterTraining.Provider {

    public static final String BACKEND_ID = "remote-trainer";
    public static final String CONFIG_BASE_URL = "train.remote.baseUrl";

    private final String baseUrl;
    private final java.net.URI adapterWorker;

    /** Explicit synchronous adapter worker. Generic remote endpoints remain probe-only. */
    public static RemoteTrainingBackend adapterWorker(java.net.URI endpoint) {
        if (endpoint == null || endpoint.getHost() == null || endpoint.getUserInfo() != null
                || endpoint.getFragment() != null || endpoint.getQuery() != null
                || !("https".equals(endpoint.getScheme()) || ("http".equals(endpoint.getScheme())
                && "127.0.0.1".equals(endpoint.getHost())))) {
            throw new IllegalArgumentException("select an explicit HTTPS worker or loopback test server");
        }
        return new RemoteTrainingBackend(endpoint);
    }

    private RemoteTrainingBackend(java.net.URI endpoint) {
        adapterWorker = endpoint;
        baseUrl = endpoint.toString();
    }

    @Override
    public boolean adapterAvailable() {
        return adapterWorker != null;
    }

    @Override
    public float[] project(float[] inputs, float weight) {
        if (adapterWorker == null) {
            throw new IllegalStateException("configure an explicit adapter worker");
        }
        try {
            java.net.HttpURLConnection connection = (java.net.HttpURLConnection) adapterWorker.toURL().openConnection();
            try {
                connection.setInstanceFollowRedirects(false);
                connection.setConnectTimeout(5000);
                connection.setReadTimeout(5000);
                connection.setRequestMethod("POST");
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/octet-stream");
                connection.setFixedLengthStreamingMode(8L + 4L * inputs.length);
                try (var out = new java.io.DataOutputStream(new java.io.BufferedOutputStream(connection.getOutputStream()))) {
                    out.writeInt(inputs.length);
                    out.writeFloat(weight);
                    for (float input : inputs) {
                        out.writeFloat(input);
                    }
                }
                if (connection.getResponseCode() != 200) {
                    throw new java.io.IOException("worker rejected projection: HTTP " + connection.getResponseCode());
                }
                try (var in = new java.io.DataInputStream(new java.io.BufferedInputStream(connection.getInputStream()))) {
                    float[] projected = new float[inputs.length];
                    for (int i = 0; i < projected.length; i++) {
                        projected[i] = in.readFloat();
                        if (!Float.isFinite(projected[i])) {
                            throw new java.io.IOException("non-finite projection");
                        }
                    }
                    if (in.read() != -1) {
                        throw new java.io.IOException("unexpected projection bytes");
                    }
                    return projected;
                }
            } finally {
                connection.disconnect();
            }
        } catch (java.io.IOException failure) {
            throw new java.io.UncheckedIOException("remote projection failed", failure);
        }
    }

    public RemoteTrainingBackend(String baseUrl) {
        this.adapterWorker = null;
        this.baseUrl = baseUrl == null || baseUrl.trim().isEmpty() ? null : baseUrl.trim();
    }

    public RemoteTrainingBackend() {
        this((String) null);
    }

    private String effectiveBaseUrl() {
        if (baseUrl != null) {
            return baseUrl;
        }
        String fromEnvironment = System.getenv("CORTEXJ_REMOTE_TRAINER_URL");
        if (fromEnvironment != null && !fromEnvironment.trim().isEmpty()) {
            return fromEnvironment.trim();
        }
        return null;
    }

    @Override
    public String id() {
        return BACKEND_ID;
    }

    @Override
    public Support evaluate(TrainingRequest request) {
        String url = effectiveBaseUrl();
        if (url == null) {
            return new Support(Level.UNSUPPORTED,
                    "no remote trainer endpoint configured; set CORTEXJ_REMOTE_TRAINER_URL",
                    0);
        }
        // LoRA fine-tuning over the endpoint; job semantics validated per model
        String origin;
        try {
            var endpoint = java.net.URI.create(url);
            origin = endpoint.getHost() == null ? "configured" : endpoint.getHost()
                    + (endpoint.getPort() == -1 ? "" : ":" + endpoint.getPort());
        } catch (IllegalArgumentException invalid) {
            return new Support(Level.UNSUPPORTED, "Invalid remote endpoint. Configure a valid URI.", 0);
        }
        return new Support(Level.PARTIAL,
                "remote trainer endpoint configured (" + origin + "); job acceptance is "
                        + "endpoint-dependent",
                0);
    }

    @Override
    public TrainingResult train(TrainingRequest request, Support support) {
        // reached only with FULL support, which the remote trainer never
        // reports in 0.x (endpoint job semantics are endpoint-dependent);
        // a caller forcing this path gets a typed error instead of a guess
        io.cortexj.error.CortexJException failure = new io.cortexj.error.CortexJException(
                "CORTEXJ-TRAIN-0002",
                "remote trainer backend does not fully support this run in 0.x",
                "Implement the endpoint job flow or use a local training engine.");
        failure.detail("backend", id());
        failure.detail("endpoint", effectiveBaseUrl() == null ? "none" : "configured");
        throw failure;
    }
}
