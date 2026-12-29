set -euo pipefail

tests="DistributionPackagingBoundaryTest${ADDITIONAL_TESTS:+,$ADDITIONAL_TESTS}"
selector='[a-zA-Z0-9_]+(#[a-zA-Z0-9_]+(\+[a-zA-Z0-9_]+)*)?'
if ! [[ "$tests" =~ ^$selector(,$selector)*$ ]]; then
  echo 'Invalid release test selector' >&2
  exit 2
fi
required=$tests
args=()
if [[ ${VERIFY_COMPOSE_TESTS:-false} != false ]]; then
  # Test both packaged variants from this installation, including both repair paths.
  shopt -s nullglob
  dir=pixivdownload-plugin-gui-compose/target
  windows=("$dir"/windows-x64/pixivdownload-plugin-gui-compose-*-windows-x64.jar)
  if (( ${#windows[@]} != 1 )); then
    echo "Expected one Compose installer artifact in $dir/windows-x64" >&2
    exit 1
  fi
  base=${windows[0]##*/}
  universal=$dir/${base%-windows-x64.jar}.jar
  if [[ ! -f "$universal" || ! -f "${windows[0]}" ]]; then
    echo "Missing Compose artifact pair for $base" >&2
    exit 1
  fi
  root=$PWD
  if [[ "$OSTYPE" == msys* ]]; then root=$(pwd -W); fi
  args+=("-Dtest.compose.universal=$root/$universal" "-Dtest.compose.artifact=$root/${windows[0]}")
  tests+=',HeadlessDependencyInstallationTest#installAndRestartWithPackagedCompose+restartPredictionReusesTheCurrentInventoryDigest'
  tests+=',PluginCatalogAcquisitionServiceTest#repairPackagedCompose'
  required="${tests}[1]+repairPackagedCompose[2]"

  if [[ $VERIFY_COMPOSE_TESTS == packaged ]]; then
    # Gradle runs on its own Windows runner, so the two packaged fixtures can use separate JVMs.
    args+=(-DforkCount=2)
  else
    # Gradle and Surefire only read the installed JARs and write separate reports.
    join_compose() {
      local status=$? compose_status=0
      wait "$compose" || compose_status=$?
      if (( compose_status || status )); then
        echo "Release checks failed: Compose=$compose_status $stage=$status" >&2
        if (( compose_status )); then exit "$compose_status"; fi
      fi
    }
    pwsh -NoProfile -File scripts/ci/verify-compose-tests.ps1 &
    compose=$!
    stage=SDK
    trap join_compose EXIT
  fi
  pwsh -NoProfile -File scripts/ci/verify-plugin-sdk.ps1
  stage=packaged
fi

IFS=',' read -r -a selectors <<< "$tests"
reports=pixivdownload-app/target/surefire-reports
mkdir -p "$reports"
for selector in "${selectors[@]}"; do
  class=${selector%%#*}
  find "$reports" -maxdepth 1 ! -type d \( -name "*.$class.txt" -o -name "TEST-*.$class.xml" \) -delete
done
mvn -B -ntp -pl pixivdownload-app -am surefire:test "-Dtest=$tests" "${args[@]}" \
  -Dsurefire.failIfNoSpecifiedTests=false -Ddistribution.packaging.require-artifacts=true \
  "-Ddistribution.packaging.require-production-credential-key=$REQUIRE_PRODUCTION_CREDENTIAL_KEY" -Dexec.skip=true
python=python3
if [[ "$OSTYPE" == msys* ]]; then python=python; fi
"$python" scripts/ci/summarize-surefire.py "$reports" --require "$required"
