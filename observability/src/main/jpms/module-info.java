module io.cortexj.observability.otel {
    requires transitive io.cortexj.api;
    requires io.opentelemetry.api;
    requires io.opentelemetry.context;
    exports io.cortexj.observability.otel;
}
