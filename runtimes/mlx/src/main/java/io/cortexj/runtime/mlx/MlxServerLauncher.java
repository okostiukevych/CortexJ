package io.cortexj.runtime.mlx;

import java.io.Closeable;
import java.io.IOException;

/**
 * Abstraction for starting and stopping a local Apple MLX inference server
 * ({@code mlx_lm.server} or compatible loopback server).
 */
public interface MlxServerLauncher {

    interface Endpoint extends Closeable {
        String baseUrl();
    }

    Endpoint launch(String modelRef, long startupTimeoutMillis) throws IOException;
}
