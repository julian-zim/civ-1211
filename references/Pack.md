# Recording the Virtopia training environment

Before a training run, record the exact JARs in its client or dedicated server snapshot. The inventory uses Python 3.11+ standard library modules. From the repository root in PowerShell, with `mc_civ` activated, run

```powershell
$env:PYTHONPATH = "python"
$mods = "$env:USERPROFILE\Files\Data\Minecraft\Civ-1211\run\mods"
python -m civ.pack scan $mods --out runs/client-baseline.json
python -m civ.pack summary runs/client-baseline.json --details
```

After changing the pack, choose a **new** output filename. Existing files are preserved. Compare the result against the baseline using

```powershell
python -m civ.pack scan $mods --out runs/client-candidate.json
python -m civ.pack compare runs/client-baseline.json runs/client-candidate.json
```

Exit code 0 means matching fingerprints, 1 means different inventories and 2 means invalid input. Minus and plus lines show the old and new files respectively. A rename appears as removal and addition. The SHA-256 fingerprint covers the complete filename-sorted array of manifest records serialized as compact JSON with sorted keys. This makes scans independent of installation path and filesystem timestamps. Each record includes a SHA-256 of all JAR bytes, so a repackaged mod can be detected even when its reported version stays the same. A fingerprint is a comparison aid and does not establish who built the file.

The scanner reads only top-level JARs and their root `fabric.mod.json` descriptors. It never loads mods or extracts files. Nested libraries contribute to their containing JAR's hash. Inactive subdirectories, configurations, world data and resource packs are outside this inventory. Gradle also supplies the project mod and Fabric API to `runModpack`. Record the Git revision and [version pins](DesignDocument.md) alongside this manifest. Keep local manifests under ignored `runs/` or private project data storage.

Treat `client` declarations as candidates for exclusion from a dedicated server. The `*` category includes omitted environment declarations and does not guarantee server compatibility. Inspect duplicate IDs and all review notices. The scanner preserves byte hashes for missing, malformed or oversized descriptors, and flags relaxed parsing of unescaped control characters. Confirm the curated server starts and runs before training.

For VSC-5, scan the stopped server snapshot separately with `python -m civ.pack scan "$CIV_SERVER/mods" --out "$DATA/Civ-1211/server-baseline.json"` after setting `PYTHONPATH` as in [the cluster guide](Cluster.md). Compare subsequent server snapshots with that server baseline. Keep the per-job `episode.json` for hashes of additional inputs.
