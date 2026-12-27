module io.cortexj.runtime.litert {
    requires transitive io.cortexj.api;
    requires io.cortexj.streaming;
    exports io.cortexj.runtime.litert;
    provides io.cortexj.spi.runtime.RuntimeProvider
            with io.cortexj.runtime.litert.LiteRtProvider;
}
