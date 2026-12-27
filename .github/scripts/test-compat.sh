#!/usr/bin/env bash
# A successful comparison alone cannot detect Maven resolving a reactor
# artifact as its own baseline. Break the API only in a temporary copy.
set -eu
baseline=${1:?Supply the published baseline version}
fixture=$(mktemp -d)
trap 'rm -rf "$fixture"' EXIT
mkdir "$fixture/api"
cp -R api/src "$fixture/api/"
# Force identical candidate and baseline coordinates even after a version bump.
for pom in pom.xml api/pom.xml; do
    # Pin the parent and explicit API version, never dependency versions.
    awk -v version="$baseline" '
        /<properties>|<dependencies>|<build>/ { stop = 1 }
        !stop && /<version>/ {
            sub(/<version>[^<]*<\/version>/, "<version>" version "</version>")
        }
        { print }
    ' "$pom" > "$fixture/$pom"
done
token=src/main/java/io/cortexj/stream/Token.java
sed 's/public int index()/public int removedIndexForTest()/' "api/$token" > "$fixture/api/$token"

if mvn -B -f "$fixture/api/pom.xml" verify -Pcompat -Dmaven.test.skip=true \
        -Dcortexj.api.baseline="$baseline" -Dcortexj.compat.skip=false > "$fixture/build.log" 2>&1; then
    echo "Compatibility gate accepted removal of Token.index()" >&2
    exit 1
fi
# A failed download or unrelated compile error must not satisfy this test.
if ! grep -Fq 'io.cortexj.stream.Token.index():METHOD_REMOVED' "$fixture/build.log"; then
    cat "$fixture/build.log" >&2
    exit 1
fi
echo "Compatibility gate detected removal of Token.index()"
