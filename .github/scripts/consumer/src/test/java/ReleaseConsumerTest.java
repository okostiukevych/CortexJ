import io.cortexj.CortexJ;
import io.cortexj.experiments.ExperimentAutoCapture;
import io.cortexj.experiments.ExperimentStore;
import io.cortexj.experiments.local.LocalExperimentStore;
import io.cortexj.planner.ModelLockfile;
import io.cortexj.nn.Linear;
import io.cortexj.research.Cards;
import io.cortexj.research.FileCardStore;
import io.cortexj.tensor.DType;
import io.cortexj.tensor.Device;
import io.cortexj.tensor.Shape;
import io.cortexj.tensor.Tensor;
import io.cortexj.tensor.cpu.CpuBackend;
import io.cortexj.tensor.tck.TensorBackendContract;
import io.cortexj.train.standard.Standard;
import io.cortexj.train.tck.TrainingBackendContract;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ReleaseConsumerTest {
    private static void loaded(Class<?> type, String artifact, String group) throws Exception {
        Path jar = Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI());
        assertEquals("cortexj-" + artifact + "-" + System.getProperty("expected." + group) + ".jar",
                jar.getFileName().toString());
    }

    @Test
    void experimentRoundTripWithImportedBom(@TempDir Path root) throws Exception {
        loaded(ExperimentStore.class, "experiments-api", "experiments");
        loaded(LocalExperimentStore.class, "experiments-local", "experiments");
        loaded(ModelLockfile.class, "api", "runtime");
        var lock = ModelLockfile.builder("org/m").revision("abc").runtimeId("cpu")
                .runtimeVersion("1").platformVersion("1").build();
        var captured = ExperimentAutoCapture.captureLocked(new LocalExperimentStore(root),
                "éпоха", 5L, "fp", lock, "cpu", "rev1", "rev2", null, Map.of("Ключ", " a\nb"), Map.of("m", "1"));
        var store = new LocalExperimentStore(root);
        var saved = store.get(captured.id());
        assertEquals(captured.name(), saved.name());
        assertEquals(" a\nb", saved.parameters().get("Ключ"));
        assertEquals("1", saved.metrics().get("m"));
        assertEquals(5L, ExperimentAutoCapture.rerunDescriptorOf(saved).seed());
        assertEquals(2, saved.schemaVersion());
        assertEquals(System.getProperty("expected.runtime"), saved.provenance().platformVersion());
        var active = store.start("active", 1L, "fp", saved.provenance().model(), "cpu");
        active.abort();
        active.close();
        assertNull(store.get(active.id()));
        assertTrue(store.delete(saved.id()));
        assertTrue(store.list().isEmpty());
    }

    @Test
    void importedBomWorksOutsideTheReactor(@TempDir Path root) throws Exception {
        loaded(CortexJ.class, "api", "runtime");
        loaded(Tensor.class, "tensor-api", "tensor");
        loaded(CpuBackend.class, "tensor-cpu", "tensor");
        loaded(TensorBackendContract.class, "tensor-tck", "tensor");
        loaded(Linear.class, "nn", "research");
        loaded(FileCardStore.class, "research", "research");
        loaded(Standard.class, "train-api", "train");
        var rating = RatingPlan.create("fixture", io.cortexj.train.TrainingData.of(
                new double[]{1, 1}, new double[]{2, 4}));
        io.cortexj.train.TrainingContracts.validatePlan(rating);
        assertEquals("adamw", rating.optimizer().id());
        assertEquals("rank-one-v1", rating.request().parameters().get("adapterMode"));
        loaded(TrainingBackendContract.class, "train-tck", "train");
        var cpu = new CpuBackend();
        try (var x = cpu.create(new double[]{1, 2}, Shape.of(2), DType.F32, Device.CPU);
             var y = cpu.sum(x)) {
            assertEquals(3.0, y.get(0));
        }
        assertNotNull(Standard.adamW(0.01));
        var store = new FileCardStore(root);
        store.saveDatasetCard("trial", new Cards.DatasetCard("fp", "sample", 2, "MIT", null));
        assertEquals(2, store.findDatasetCard("trial").orElseThrow().rows());
    }
}
