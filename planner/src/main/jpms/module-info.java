module io.cortexj.planner {
    requires transitive io.cortexj.api;
    requires io.cortexj.spi.kit;
    requires io.cortexj.model;
    requires io.cortexj.hardware;
    requires io.cortexj.cache;
    exports io.cortexj.planner.policy;
    exports io.cortexj.planner.benchmark;
    exports io.cortexj.planner.internal to io.cortexj.core;
}
