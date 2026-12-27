# Porting checklist

The mod replicates two vanilla behaviors and leans on two vanilla-API
contracts. The replications are the port risk: their bytes are ours and they
fail silently (wrong coordinates, not crashes). The contracts are cheaper:
vanilla's own methods are called directly, so they only break if Mojang
moves the decision elsewhere, which the constant-pool audit sees.

## 1. The replicated and contracted behaviors

| ours | vanilla source of truth | kind | breaks as |
|---|---|---|---|
| `SetDraw.order` | the weighted without-replacement draw in `ChunkGenerator.createStructures` (`WorldgenRandom` + `setLargeFeatureSeed`, weight-subtraction roll, remove and retry on rejection); the multi-set trust rests on this | replication | wrong structure type or false absences in shared placements |
| `ShadowScan.parse` | `StructureCheck.tryLoadFromStorage` (NBT shape, datafix context) | replication | wrong absences (status-gated: an unrecognized format on a decided chunk fails to a load, not into the math) |
| `structureCanStart` / `mathCanStart` | `Structure.generate` calling the same `findValidGenerationPoint` (all math trust rests on this) | contract | wrong positions, only if the decision moves |
| `ClimateMetric`, `ProvenRejection`, `RivalCheck`, `ColumnBand` | `Climate.Parameter.distance`, `Climate.ParameterPoint.fitness` and the biome tree's pick (26.4: half-open intervals, an offset counts as at least 1) | replication | missing or false biome hits |
| `StructurePlacement.isStructureChunk` calls in both engines | `ChunkGenerator.createStructures` calling the same composed filter | contract | wrong candidates, only if the entry point changes |

## 2. Mapping-fragile surfaces

- `MinecraftServerAccessor` binds the private field name `storageSource`.
  A rename crashes at startup (`defaultRequire: 1`).
- `ChunkGeneratorMixin` targets `findNearestMapStructure`; a signature change
  crashes at startup. Both crashes are the intended failure mode: loud.

## 3. The differential run

```
test/run.sh
```

Boots the dev server on seed 20260821, runs the battery in `test/commands.txt`
(async engine, generation-backed sync engine via the in-repo dev-only `src/lab`
mod, and the parse tripwire), and diffs the coordinates against
`test/golden/<mc-version>.txt`. Empty diff = ship.

`test/run-both.sh` runs all four supported versions: 26.1.2 and 26.2 (one jar),
26.3 and 26.4.1. The goldens are per-version files. When two of them are
identical, worldgen did not move between those versions; when they differ,
each records its own truth.

`MC_TARGET=26.3 test/run.sh` runs the 26.3 variant, `MC_TARGET=26.4` the 26.4 one. `test/oracle.py` is the
stronger check: it asks LocateMore and unmodified vanilla (`lmlab bypass on`)
the same plain `/locate` at fixed origins and classifies each pair (same, none,
mod_nearer, mod_beyond, VIOLATION); stage 2 re-asks vanilla from every
mod_nearer answer to prove the hit is real. The recipe is in its docstring. A
blessed golden must agree with this oracle, never come from the mod alone.

## 4. When the diff is not empty

Check two of the moved coordinates by hand against an UNMODIFIED vanilla
server on the same seed (`/locate structure ...` at 0,100,0):

- Vanilla moved too: worldgen changed this MC version. Re-bless with
  `test/run.sh --bless` and record the MC version and what moved in the
  commit message. The golden directory's history is the mod's record of
  vanilla worldgen changes.
- Vanilla did not move: you broke a replication. Do not bless. Start at the
  table in section 1.

## 5. Runtime tripwires (already shipped)

- `math=hits/loads` and `draw=hits/loads` referees in the summary line audit
  every remaining multi-set load (distrusted or oversized sets); a miss logs a
  WARN with seed, dimension and chunk, and a draw miss additionally distrusts
  that placement for the session, falling back to chunk loads.
- `/locatemore verify <structure>` compares the replicated NBT parse against
  vanilla's independent path over the 20 nearest.

These catch drift after release; the differential run catches it before.

## Comparing speed

Put the old and the new checkout on the same drive, run the same battery
(`BATTERY=<file> RAW_ONLY=1 test/run.sh`) on them alternately, and compare the
fastest time per command over several runs. Repeated structure searches mostly
read chunk files, so another drive alone can triple them, and a busy machine
moves single runs by a factor of two.
