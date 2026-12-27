import io.cortexj.train.Device;
import io.cortexj.train.TrainingData;
import io.cortexj.train.TrainingPlan;
import io.cortexj.train.TrainingRequest;
import io.cortexj.train.TrainingStrategy;
import io.cortexj.train.standard.Loss;
import io.cortexj.train.standard.Standard;

class RatingPlan {
    static TrainingPlan create(String fingerprint, TrainingData data) {
        var request = TrainingRequest.builder()
                .model("mean-rating").dataset(fingerprint).data(data)
                .strategy(TrainingStrategy.LORA).epochs(5).learningRate(0.05)
                .parameter("adapterMode", "rank-one-v1")
                .parameter("revision", "unit-projection-v1")
                .parameter("seed", "42").build();
        return new TrainingPlan(request, Standard.adamW(request.learningRate()),
                Loss.meanSquaredError(), null, null, null, null, Device.CPU);
    }
}
