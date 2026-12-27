module io.cortexj.runtime.openvino {
    requires transitive io.cortexj.api;
    requires io.cortexj.spi.kit;
    requires io.cortexj.streaming;
    requires com.fasterxml.jackson.databind;
    exports io.cortexj.runtime.openvino;
    provides io.cortexj.spi.runtime.RuntimeProvider
            with io.cortexj.runtime.openvino.OpenVinoProvider;
}
