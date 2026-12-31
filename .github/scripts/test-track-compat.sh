#!/usr/bin/env bash
# Run after the compat reactor. The baseline lives outside the candidate build.
set -eu
fixture=$(mktemp -d)
trap 'rm -rf "$fixture"' EXIT
cp pom.xml "$fixture/"

# Use the published baseline selected by each module. Only the expected
# removal counts as a successful negative control.
check_module_removal() {
    local track=$1 module=$2 class=$3 method=$4 argument=$5
    shift 5
    local dir="$track/$track-$module"
    local source="$dir/src/main/java/io/cortexj/$track/$class.java"
    local owner="io.cortexj.$track.${class//\//.}"
    local log="$fixture/$track-$module.log"
    mkdir -p "$fixture/$dir"
    cp -R "$dir"/{src,pom.xml} "$fixture/$dir/"
    sed "s/$method(/removedForTest(/g" "$source" > "$fixture/$source"
    if mvn -B -f "$fixture/$dir/pom.xml" verify -Pcompat -Dmaven.test.skip=true "$@" > "$log" 2>&1; then
        echo "$track compatibility gate accepted removal of $owner.$method($argument)" >&2
        exit 1
    fi
    if ! grep -Fq "$owner.$method($argument):METHOD_REMOVED" "$log"; then
        cat "$log" >&2
        exit 1
    fi
    echo "$track compatibility gate detected removal of $owner.$method($argument)"
}
check_module_removal data api Fingerprint sha256Hex java.lang.String
check_module_removal data arrow arrow/ArrowFrame readStream java.io.InputStream

# Until promotion compare against the published RC1. Once enabled, use the
# actual track settings so disabling the compatibility gate breaks CI.
experiment_flags=()
if grep -Fq '<cortexj.experiments.baseline>none</cortexj.experiments.baseline>' pom.xml; then
    experiment_flags=(-Dcortexj.experiments.baseline=1.0.4-RC1 -Dcortexj.compat.experiments.skip=false)
    mvn -B -ntp -pl experiments/experiments-local -am verify -Pcompat -DskipTests "${experiment_flags[@]}"
fi
check_module_removal experiments api RetentionPolicy keepLast int "${experiment_flags[@]}"
check_module_removal experiments local local/LocalExperimentStore root "" "${experiment_flags[@]}"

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
