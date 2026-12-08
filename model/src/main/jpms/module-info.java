module io.cortexj.model {
    requires transitive io.cortexj.api;
    requires java.logging;
    exports io.cortexj.model.artifact;
    exports io.cortexj.model.descriptor;
    exports io.cortexj.model.token;
    uses io.cortexj.spi.artifact.ArtifactInspector;
}
