module io.cortexj.runtime.onnxgenai {
    requires transitive io.cortexj.api;
    requires io.cortexj.streaming;
    exports io.cortexj.runtime.onnxgenai;
    provides io.cortexj.spi.runtime.RuntimeProvider
            with io.cortexj.runtime.onnxgenai.OnnxGenAiProvider;
}
