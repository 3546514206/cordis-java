#!/bin/bash
# 用 javac 编译各模块（输出到 build/<module>/），并通过 JUnit Platform launcher 运行其测试。
# 用法: ./run-tests.sh [module ...]（默认：所有含源码的模块）
set -euo pipefail
cd "$(dirname "$0")"
M2=~/.m2/repository
JUNIT="$M2/org/junit/jupiter/junit-jupiter-api/5.11.0/junit-jupiter-api-5.11.0.jar:$M2/org/junit/platform/junit-platform-commons/1.11.0/junit-platform-commons-1.11.0.jar:$M2/org/opentest4j/opentest4j/1.3.0/opentest4j-1.3.0.jar:$M2/org/apiguardian/apiguardian-api/1.1.2/apiguardian-api-1.1.2.jar"
ENGINE="$M2/org/junit/jupiter/junit-jupiter-engine/5.11.0/junit-jupiter-engine-5.11.0.jar:$M2/org/junit/platform/junit-platform-engine/1.11.0/junit-platform-engine-1.11.0.jar:$M2/org/junit/platform/junit-platform-launcher/1.11.0/junit-platform-launcher-1.11.0.jar"
YAML="$M2/org/yaml/snakeyaml/2.2/snakeyaml-2.2.jar"
LIBS="$JUNIT:$ENGINE:$YAML"
# 按依赖拓扑排序；未列出的模块排在最后（字母序）
ORDER=(cordis-core cordis-logger cordis-logger-console cordis-fs cordis-spec cordis-group cordis-timer cordis-include)
MODULES=("$@")
if [ ${#MODULES[@]} -eq 0 ]; then
  MODULES=("${ORDER[@]}")
  for d in cordis-*; do
    case " ${ORDER[*]} " in *" $d "*) ;; *) MODULES+=("$d") ;; esac
  done
fi
sorted=()
for known in "${ORDER[@]}"; do
  for m in "${MODULES[@]}"; do
    if [ "$m" = "$known" ]; then sorted+=("$m"); fi
  done
done
for m in "${MODULES[@]}"; do
  case " ${sorted[*]} " in *" $m "*) ;; *) sorted+=("$m") ;; esac
done
if [ ${#sorted[@]} -gt 0 ]; then MODULES=("${sorted[@]}"); fi
rm -rf target/tools && mkdir -p target/tools
javac -cp "$JUNIT:$ENGINE" -d target/tools tools/RunTests.java
status=0
for module in "${MODULES[@]}"; do
  [ -d "$module/src" ] || continue
  [ -n "$(find "$module/src" -name '*.java' 2>/dev/null)" ] || continue
  echo "== $module"
  # 输出到 build/ 下，不与 IDEA/Maven 的 target/ 目录互相覆盖
  out="$PWD/build/$module"
  rm -rf "$out" && mkdir -p "$out/classes" "$out/test-classes"
  deps=""
  for other in cordis-core cordis-*; do
    [ "$other" != "$module" ] && [ -d "build/$other/classes" ] && deps="$deps:$PWD/build/$other/classes"
  done
  [ -f "$module/lib" ] && deps="$deps:$(ls $module/lib/*.jar 2>/dev/null | tr '\n' ':')"
  javac -Xlint:-options -cp "${deps#:}:$LIBS" -d "$out/classes" $(find "$module/src/main" -name '*.java')
  if [ -n "$(find "$module/src/test" -name '*.java' 2>/dev/null)" ]; then
    javac -Xlint:-options -cp "$out/classes:$deps:$LIBS" -d "$out/test-classes" $(find "$module/src/test" -name '*.java')
    tests=$(cd "$out/test-classes" && find . -name '*Test.class' ! -name '*$*' | sed 's#^\./##; s#\.class$##; s#/#.#g')
    timeout 180 java -Djunit.platform.execution.timeout.default=5000 -Djunit.platform.execution.timeout.thread.mode.default=SEPARATE_THREAD -cp "target/tools:$out/classes:$out/test-classes:$deps:$LIBS" RunTests $tests || status=1
  fi
done
exit $status
