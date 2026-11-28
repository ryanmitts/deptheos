#!/usr/bin/env bash
# Regenerate licenses/android-libraries.txt: every Java and Kotlin library
# the Android app's release build ships, with the license its POM names,
# which script/notices.sh puts in the notices. Rerun after changing a
# dependency in android/; the release build fails while the list is out
# of date (`checkLicenses` in android/app/build.gradle.kts).
#
# Usage: script/android-licenses.sh
set -euo pipefail

cd "$(dirname "$0")/.."
export JAVA_HOME="${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}"

tree=$(mktemp)
trap 'rm -f "$tree"' EXIT
(cd android && ./gradlew -q -Pdeptheos.engine=skip :app:dependencies --configuration releaseRuntimeClasspath) >"$tree"

python3 - "$tree" licenses/android-libraries.txt <<'PY'
import glob, os, re, sys

tree, out = sys.argv[1:]
found = {}
for g, a, v, r in re.findall(r'([\w.\-]+):([\w.\-]+):([\w.\-]+)(?: -> ([\w.\-]+))?', open(tree).read()):
    found[(g, a)] = r or v

# The names POMs give, in SPDX's words.
spdx = {
    "The Apache Software License, Version 2.0": "Apache-2.0",
    "The Apache License, Version 2.0": "Apache-2.0",
    "Apache-2.0": "Apache-2.0",
    "BSD-3-Clause": "BSD-3-Clause",
}
# POMs that name no license of their own: their parent's.
parents = {"guava-parent": "Apache-2.0"}

cache = os.path.expanduser("~/.gradle/caches/modules-2/files-2.1")
lines = []
for (g, a), v in sorted(found.items()):
    poms = glob.glob(f"{cache}/{g}/{a}/{v}/*/{a}-{v}.pom")
    if not poms:
        sys.exit(f"no POM for {g}:{a}:{v} in Gradle's cache")
    pom = open(poms[0]).read()
    names = re.findall(r"<license>\s*<name>([^<]+)</name>", pom)
    if names == ["LGPL-2.1-or-later", "Apache-2.0"]:
        license = "Apache-2.0 OR LGPL-2.1-or-later"
    elif names:
        unknown = [n for n in names if n not in spdx]
        if unknown:
            sys.exit(f"{g}:{a}:{v}: a license not yet known here: {unknown}")
        license = " AND ".join(sorted({spdx[n] for n in names}))
    else:
        parent = re.search(r"<parent>.*?<artifactId>([^<]+)", pom, re.S)
        if not parent or parent.group(1) not in parents:
            sys.exit(f"{g}:{a}:{v}: its POM names no license")
        license = parents[parent.group(1)]
    lines.append(f"{g}:{a}:{v}\t{license}")

with open(out, "w") as f:
    f.write("# The Android app's Java and Kotlin libraries and their licenses (script/android-licenses.sh).\n")
    f.write("\n".join(lines) + "\n")
print(f"{len(lines)} libraries in {out}")
PY
