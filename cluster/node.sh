#!/usr/bin/env bash
# One Slurm task per node. torchrun starts one Python worker per allocated GPU.
set -euo pipefail
mode=$1
shift
nvidia-smi --query-gpu=name,driver_version,memory.total --format=csv
"$CIV_PYTHON" - "$CIV_GPUS" <<'PY'
import sys, torch
print(sys.version, torch.__version__, torch.version.cuda)
if torch.cuda.device_count() != int(sys.argv[1]):
    raise SystemExit("Expected the requested GPUs to be visible. Check CUDA wheel, driver and Slurm allocation.")
for i in range(torch.cuda.device_count()):
    print(i, torch.cuda.get_device_name(i), torch.ones(1, device=f"cuda:{i}").item())
PY
if [[ $mode == live ]]; then
    exec "$CIV_PYTHON" cluster/live_job.py "$@"
fi
if [[ $SLURM_JOB_NUM_NODES == 1 ]]; then
    launcher=(--standalone)
else
    launcher=(--nnodes="$SLURM_JOB_NUM_NODES" --rdzv-id="$SLURM_JOB_ID" --rdzv-backend=c10d
        --rdzv-endpoint="$CIV_LEADER:$((20000 + SLURM_JOB_ID % 20000))")
fi
if [[ $mode == smoke ]]; then
    config=(--envs 128 --horizon 16 --minibatch 32 --hidden 256 --updates 3 --epochs 2
        --save-every 1 --eval-every 2 --log-every 1)
else
    config=(--envs 4096 --horizon 64 --minibatch 256 --hidden 256 --updates 10000
        --save-every 100 --eval-every 100 --log-every 10)
fi
if [[ ${CIV_RESUME:-0} == 1 ]]; then
    config+=(--resume "$CIV_OUT/latest.pt")
elif [[ -n ${CIV_INIT:-} ]]; then
    config+=(--init "$CIV_INIT")
fi
exec "$CIV_PYTHON" -m torch.distributed.run "${launcher[@]}" --nproc-per-node="$CIV_GPUS" \
    -m civ.train --device cuda --amp --out "$CIV_OUT" "${config[@]}" "$@"
