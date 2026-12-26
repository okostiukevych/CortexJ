module io.cortexj.runtime.mlx {
    requires transitive io.cortexj.api;
    requires io.cortexj.streaming;
    requires com.fasterxml.jackson.databind;
    exports io.cortexj.runtime.mlx;
    provides io.cortexj.spi.runtime.RuntimeProvider
            with io.cortexj.runtime.mlx.MlxProvider;
}
