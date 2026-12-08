module io.cortexj.runtime.executorch {
    requires transitive io.cortexj.api;
    requires io.cortexj.streaming;
    exports io.cortexj.runtime.executorch;
    provides io.cortexj.spi.runtime.RuntimeProvider
            with io.cortexj.runtime.executorch.ExecuTorchProvider;
}
