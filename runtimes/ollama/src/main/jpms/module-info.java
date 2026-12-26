module io.cortexj.runtime.ollama {
    requires transitive io.cortexj.api;
    requires io.cortexj.spi.kit;
    requires io.cortexj.streaming;
    requires com.fasterxml.jackson.databind;
    exports io.cortexj.runtime.ollama;
    provides io.cortexj.spi.runtime.RuntimeProvider
            with io.cortexj.runtime.ollama.OllamaProvider;
}
