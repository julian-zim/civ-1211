#!/usr/bin/env bash
# Submit from a shared checkout. No GPU or account is chosen implicitly.
set -euo pipefail
umask 077
cd "$(dirname "$0")/.."
fail() { echo "$*" >&2; exit 2; }

case ${1:-} in
    a40) queue=zen2_0256_a40x2 ;;
    a100) queue=zen3_0512_a100x2 ;;
    *) fail "usage: bash cluster/submit.sh a40|a100 smoke|train|live [training options]" ;;
esac
mode=${2:-}
case $mode in
    smoke) default_time=00:10:00 ;;
    train) default_time=04:00:00 ;;
    live)  default_time=01:00:00 ;;
    *) fail "Choose smoke, train or live" ;;
esac
shift 2
export CIV_GPUS=${CIV_GPUS:-1}
nodes=${CIV_NODES:-1}
[[ $CIV_GPUS =~ ^[12]$ && $nodes =~ ^[1-9][0-9]*$ ]] || fail "Invalid GPU or node count"
(( nodes == 1 || CIV_GPUS == 2 )) || fail "VSC-5 requires both GPUs on each node for multi-node jobs"
[[ $mode != live || $CIV_GPUS == 1 ]] || fail "Live mode uses one GPU on one node"
[[ ${CIV_RUN:-new} =~ ^[A-Za-z0-9][A-Za-z0-9._-]*$ ]] || fail "Use a simple run name"
[[ ${CIV_RESUME:-0} =~ ^[01]$ ]] || fail "CIV_RESUME must be 0 or 1"
if [[ ${CIV_RESUME:-0} == 1 ]]; then
    [[ -n ${CIV_RUN:-} && -z ${CIV_INIT:-} ]] || fail "Resume requires CIV_RUN and no CIV_INIT"
fi
for arg in "$@"; do
    case $arg in
        --out*|--init*|--resume*|--device*|--checkpoint*|--run-dir*|--port*)
            fail "Use CIV_RUN, CIV_INIT or CIV_RESUME instead of $arg. The job owns output paths and devices." ;;
    esac
done
export CIV_ROOT=${CIV_ROOT:-${DATA:?Set DATA to the shared project volume}/Civ-1211}
[[ $CIV_ROOT = /* ]] || fail "CIV_ROOT must be an absolute shared path"
export CIV_PYTHON=${CIV_PYTHON:-$(command -v python)}
options=(--job-name="civ-$mode" --partition="$queue" --qos="${CIV_QOS:-$queue}"
    --gres="gpu:$CIV_GPUS" --ntasks="$nodes" --ntasks-per-node=1 --cpus-per-task=8
    --time="${CIV_TIME:-$default_time}" --output="$CIV_ROOT/jobs/%j.log")
if (( CIV_GPUS == 2 )); then options+=(--nodes="$nodes"); fi
if [[ -n ${CIV_ACCOUNT:-} ]]; then options+=(--account="$CIV_ACCOUNT"); fi
if [[ ${CIV_TEST_ONLY:-0} == 1 ]]; then options+=(--test-only); fi
submit=(sbatch "${options[@]}" cluster/vsc5.sbatch "$mode" "$@")
printf '%q ' "${submit[@]}"
echo
if [[ ${CIV_DRY_RUN:-0} == 1 ]]; then exit 0; fi
[[ -x $CIV_PYTHON ]] || fail "Set CIV_PYTHON to the environment's Python executable"
[[ -z ${CIV_INIT:-} || -f $CIV_INIT ]] || fail "Missing CIV_INIT checkpoint"
if [[ $mode == live ]]; then
    [[ -f ${CIV_SERVER:?Set CIV_SERVER to a prepared server directory}/fabric-server-launch.jar ]] ||
        fail "Missing fabric-server-launch.jar"
fi
mkdir -p "$CIV_ROOT/jobs"
exec "${submit[@]}"
