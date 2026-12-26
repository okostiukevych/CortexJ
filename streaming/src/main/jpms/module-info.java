module io.cortexj.streaming {
    requires transitive io.cortexj.api;
    // Provider implementation helpers are not part of the consumer API.
    exports io.cortexj.stream.internal to
            io.cortexj.runtime.remote,
            io.cortexj.runtime.ollama,
            io.cortexj.runtime.triton,
            io.cortexj.runtime.mlx,
            io.cortexj.runtime.openvino,
            io.cortexj.runtime.onnxgenai,
            io.cortexj.runtime.litert,
            io.cortexj.runtime.executorch;
}
