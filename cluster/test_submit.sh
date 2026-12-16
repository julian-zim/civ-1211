#!/usr/bin/env bash
# Offline checks. This never calls sbatch.
set -euo pipefail
cd "$(dirname "$0")/.."
export CIV_DRY_RUN=1 CIV_ROOT=/mock/Civ-1211 CIV_PYTHON=/mock/python
unset CIV_RUN CIV_INIT CIV_RESUME CIV_QOS CIV_GPUS CIV_NODES
for f in cluster/*.sh cluster/*.sbatch; do bash -n "$f"; done

single=$(bash cluster/submit.sh a40 live --seed 41)
[[ $single == *"--partition=zen2_0256_a40x2 --qos=zen2_0256_a40x2 --gres=gpu:1"* ]]
[[ $single != *"--nodes="* && $single == *"live --seed 41"* ]]
multi=$(CIV_NODES=3 CIV_GPUS=2 bash cluster/submit.sh a100 train)
[[ $multi == *"--partition=zen3_0512_a100x2 --qos=zen3_0512_a100x2 --gres=gpu:2 --ntasks=3"* ]]
[[ $multi == *"--nodes=3"* ]]
reject() {
    if "$@" >/dev/null 2>&1; then echo "Unexpected success: $*" >&2; exit 1; fi
}
CIV_NODES=2 reject bash cluster/submit.sh a100 train
CIV_GPUS=2 reject bash cluster/submit.sh a40 live
CIV_RUN=../bad reject bash cluster/submit.sh a40 smoke
CIV_RESUME=1 reject bash cluster/submit.sh a100 train
reject bash cluster/submit.sh a40 train --out elsewhere

# Substitute echo for Python to exercise launch arguments with no scheduler or GPU.
nvidia-smi() { :; }
export -f nvidia-smi
export CIV_PYTHON=/bin/echo CIV_OUT=/mock/out CIV_GPUS=1 SLURM_JOB_NUM_NODES=1
smoke=$(bash cluster/node.sh smoke --seed 41)
[[ $smoke == *"--standalone --nproc-per-node=1 -m civ.train"* && $smoke == *"--seed 41"* ]]
export CIV_GPUS=2 SLURM_JOB_NUM_NODES=3 CIV_LEADER=nodeA SLURM_JOB_ID=1211
resume=$(CIV_RESUME=1 bash cluster/node.sh train)
[[ $resume == *"--nnodes=3 --rdzv-id=1211 --rdzv-backend=c10d"* ]]
[[ $resume == *"--rdzv-endpoint=nodeA:21211 --nproc-per-node=2"* ]]
[[ $resume == *"--resume /mock/out/latest.pt"* ]]
echo "Submission checks passed"
