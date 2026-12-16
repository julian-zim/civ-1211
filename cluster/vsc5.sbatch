#!/usr/bin/env bash
#SBATCH --signal=B:USR1@180
#SBATCH --no-requeue
# GPU count, partition, QoS, job name, resources and output come from submit.sh.
set -euo pipefail
umask 077
cd "$SLURM_SUBMIT_DIR"
mode=$1
shift
name=${CIV_RUN:-$mode-$SLURM_JOB_ID}
export CIV_OUT="$CIV_ROOT/runs/$name"
export CIV_JOB="$CIV_ROOT/jobs/$SLURM_JOB_ID"
mkdir -p "$CIV_ROOT/runs"
mkdir "$CIV_JOB"
exec 9>"$CIV_ROOT/runs/.$name.lock"
flock -n 9 || { echo "$name is already running" >&2; exit 1; }
if [[ ${CIV_RESUME:-0} == 1 ]]; then
    [[ -s $CIV_OUT/latest.pt ]] || { echo "No checkpoint for $name" >&2; exit 1; }
elif [[ -e $CIV_OUT ]]; then
    echo "$name exists. Pick a fresh CIV_RUN or explicitly resume." >&2
    exit 1
fi
export CIV_STOP_FILE="$CIV_JOB/stop"
trap 'echo "Requested graceful checkpoint"; touch "$CIV_STOP_FILE"' USR1 TERM
export PYTHONPATH="$PWD/python" PYTHONNOUSERSITE=1 PYTHONUNBUFFERED=1
export OMP_NUM_THREADS=2 MKL_NUM_THREADS=2
hosts=$(scontrol show hostnames "$SLURM_JOB_NODELIST")
export CIV_LEADER=${hosts%%$'\n'*}
printf 'Run %s on %s, stop file %s\n' "$CIV_OUT" "$hosts" "$CIV_STOP_FILE"
git rev-parse HEAD > "$CIV_JOB/revision.txt"
"$CIV_PYTHON" -m pip list --format=freeze --disable-pip-version-check > "$CIV_JOB/packages.txt"

# Bash runs a pending trap promptly during wait. Never send USR1 to torchrun itself.
srun --ntasks="$SLURM_JOB_NUM_NODES" --ntasks-per-node=1 --cpus-per-task="$SLURM_CPUS_PER_TASK" \
    --kill-on-bad-exit=1 bash cluster/node.sh "$mode" "$@" &
step=$!
while true; do
    if wait "$step"; then exit 0; else status=$?; fi
    if ! kill -0 "$step" 2>/dev/null; then exit "$status"; fi
done
