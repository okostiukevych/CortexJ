#!/usr/bin/env bash
# Run after the compat reactor. The baseline lives outside the candidate build.
set -eu
fixture=$(mktemp -d)
trap 'rm -rf "$fixture"' EXIT
mkdir -p "$fixture/data/data-api" "$fixture/io/cortexj/cortexj-data-api/1.0.0"
cp pom.xml "$fixture/"
cp -R data/data-api/{src,pom.xml} "$fixture/data/data-api/"
for jar in data/data-api/target/cortexj-data-api-[0-9]*.jar; do
    case "$jar" in *-tests.jar|*-sources.jar|*-javadoc.jar) continue ;; esac
    cp "$jar" "$fixture/io/cortexj/cortexj-data-api/1.0.0/cortexj-data-api-1.0.0.jar"
done
compare() {
    mvn -B -f "$fixture/data/data-api/pom.xml" verify -Pcompat -Dmaven.test.skip=true \
        -Dcortexj.api.baseline=unrelated-runtime -Dcortexj.data.baseline=1.0.0 \
        -Dcortexj.compat.data.skip=false -Dcortexj.compat.repository="file://$fixture"
}
compare
schema=src/main/java/io/cortexj/data/Fingerprint.java
sed 's/sha256Hex(/renamedForTest(/g' "data/data-api/$schema" > "$fixture/data/data-api/$schema"
if compare > "$fixture/build.log" 2>&1; then
    echo "Track compatibility gate accepted a breaking change" >&2
    exit 1
fi
if ! grep -Fq 'io.cortexj.data.Fingerprint.sha256Hex(java.lang.String):METHOD_REMOVED' "$fixture/build.log"; then
    cat "$fixture/build.log" >&2
    exit 1
fi
echo "Track compatibility gate detected the incompatible Data change"

# Use the default Tensor settings, so accidentally disabling the gate fails CI.
mkdir -p "$fixture/tensor/tensor-api"
cp -R tensor/tensor-api/{src,pom.xml} "$fixture/tensor/tensor-api/"
schema=src/main/java/io/cortexj/tensor/Tensor.java
sed 's/boolean isView()/boolean removedViewForTest()/' "tensor/tensor-api/$schema" > "$fixture/tensor/tensor-api/$schema"
if mvn -B -f "$fixture/tensor/tensor-api/pom.xml" verify -Pcompat -Dmaven.test.skip=true > "$fixture/tensor.log" 2>&1; then
    echo "Tensor compatibility gate accepted a breaking change" >&2
    exit 1
fi
if ! grep -Fq 'io.cortexj.tensor.Tensor.isView():METHOD_REMOVED' "$fixture/tensor.log"; then
    cat "$fixture/tensor.log" >&2
    exit 1
fi
echo "Track compatibility gate detected the incompatible Tensor change"

# Exercise Train's default baseline on an isolated copy, including internal callers.
mkdir -p "$fixture/train/train-api"
cp -R train/train-api/{src,pom.xml} "$fixture/train/train-api/"
for name in TrainingPlan TrainingJobs AdapterTraining; do
    source="train/train-api/src/main/java/io/cortexj/train/$name.java"
    sed 's/evaluation()/removedEvaluationForTest()/g' "$source" > "$fixture/$source"
done
if mvn -B -f "$fixture/train/train-api/pom.xml" verify -Pcompat -Dmaven.test.skip=true > "$fixture/train.log" 2>&1; then
    echo "Train compatibility gate accepted a breaking change" >&2
    exit 1
fi
if ! grep -Fq 'io.cortexj.train.TrainingPlan.evaluation():METHOD_REMOVED' "$fixture/train.log"; then
    cat "$fixture/train.log" >&2
    exit 1
fi
echo "Train compatibility gate detected the incompatible TrainingPlan change"

# Run both Research modules with the defaults used by CI. A compilation
# failure or a missing baseline must never count as a detected removal.
check_research_removal() {
    local module=$1 source=$2 method=$3 owner=$4
    local dir="research/$module"
    local log="$fixture/$module.log"
    mkdir -p "$fixture/$dir"
    cp -R "$dir"/{src,pom.xml} "$fixture/$dir/"
    source="$dir/src/main/java/io/cortexj/$module/$source.java"
    sed "s/ $method()/ removedForTest()/" "$source" > "$fixture/$source"
    if mvn -B -f "$fixture/$dir/pom.xml" verify -Pcompat -Dmaven.test.skip=true > "$log" 2>&1; then
        echo "Research compatibility gate accepted removal of $owner.$method()" >&2
        exit 1
    fi
    if ! grep -Fq "io.cortexj.$module.$owner.$method():METHOD_REMOVED" "$log"; then
        cat "$log" >&2
        exit 1
    fi
    echo "Research compatibility gate detected removal of $owner.$method()"
}
check_research_removal research Cards checksumPresent 'Cards$ExperimentBundle'
check_research_removal nn ShardedLinear shards ShardedLinear
