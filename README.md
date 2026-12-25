# Offline Progression - Vanilla Machine & Hopper Automation Replay (Minecraft 1.20.1 / Fabric)

Singleplayer-focused offline progression that works by **replaying the real vanilla block entity
tickers** (calling `BlockEntityTicker#tick` returned by the block itself), not by modelling furnace
arithmetic. Production-hardened on a dedicated 1.20.1 Fabric server (config, versioned clock and
ledger schema with safe migration/corruption handling, save-performance fixes, lifecycle and stress
verification). Replay covers isolated machines and vanilla hopper automation connected to those
machines, including components that span chunk boundaries. Cross-chunk batches are protected by a
durable write-ahead journal with crash-safe rollback/roll-forward and idempotent recovery. Handled
block entities:

- the three vanilla furnace-family block entity types (`minecraft:furnace`, `minecraft:smoker`,
  `minecraft:blast_furnace`), accepted only with their exact vanilla `BlockEntityType`;
- vanilla brewing stands (`minecraft:brewing_stand`, exact vanilla `BrewingStandBlockEntity` type,
  `BlockEntityType.BREWING_STAND` and `BrewingStandBlock`);
- vanilla hoppers (`minecraft:hopper`, exact `HopperBlockEntity`/`BlockEntityType.HOPPER`/
  `HopperBlock`) as replayable tickable members of connected components;
- vanilla chests (single, trapped, double), and barrels as supported passive inventory endpoints
  for hoppers, including across chunk boundaries.

Modded subclasses / custom blocks are intentionally rejected. No Create or AE2 compatibility is
implemented (see **Create compatibility — Phase 0 research** at the end of this document), and there
is no mob spawning, redstone or statistical rate model. Stage 2 cross-chunk replay and durable
journaling are implemented; Stage 3 and Create integration are not.

## Build

- Minecraft 1.20.1, Yarn `1.20.1+build.1`, Fabric Loader `0.15.11`, Fabric API `0.87.0+1.20.1`.
- Loom `1.11.8` (classic, Yarn mappings), Gradle wrapper `9.0`.
- `JAVA_HOME` must point to JDK 21 to run Gradle/Loom. The mod is compiled with `--release 17`
  and the game runtime is launched with the Java 17 toolchain.

```
gradlew build          # produces build/libs/offlineprogression-0.1.0.jar
gradlew runServer      # dedicated dev server in ./run (needs run/eula.txt with eula=true)
```

If the Gradle wrapper distribution cannot be downloaded, use a local Gradle 9.x with
`JAVA_HOME` pointing at JDK 21: `gradle build --console=plain`.

Final built production JAR (2026-12-21): `build/libs/offlineprogression-0.1.0.jar`
(absolute: `C:\Users\march\Documents\idle-mod\build\libs\offlineprogression-0.1.0.jar`), 98,617 bytes,
SHA-256 `B4309AD77C7CE2851EBC176A6A7EADA012C0313598E9CCE3DCF929E1A92E2A2E`. The separate `difftest`
source set is test-only and is **not** included in this JAR.

## Stage 0 + Stage 1 + Stage 2: connected-component hopper automation and cross-chunk journaling

This implements **Stage 0** (foundations for connected-component replay), **Stage 1** (exact
single-chunk hopper automation with existing vanilla machines), and **Stage 2** (cross-chunk
connected components with durable journaling, crash recovery, and fail-closed validation). Stage 3
and Create are untouched.

### Architecture changes

- **`ComponentPlanner`** discovers the chunk's tickable vanilla block entities, resolves each
  hopper's output (facing) and input (block above) endpoints, unions hopper-connected tickables,
  supported passive containers and double-chest halves into undirected components, validates every
  component before replay, rejects unsafe configurations fail-closed, and computes component-wide
  quiescence. Discovery follows loaded chunks transitively: a component that reaches into a
  neighbouring chunk closes over every component in that chunk, so all participating chunks are
  validated and advanced in lockstep. Chunk access is non-loading
  (`getChunk(..., FULL, false)`); an unavailable required chunk rejects the whole component.
  Ticker discovery reads the global `World.blockEntityTickers`/`pendingBlockEntityTickers` lists
  (via `WorldAccessor`) to assign each member its vanilla ticker order across chunks.
- **`HopperReplay`** replays the vanilla hopper ticker (`HopperBlock#getTicker`) on exact vanilla
  `HopperBlockEntity`s; quiescence is evaluated by the component planner, not per hopper in isolation.
- **`CatchupService`** replays a validated plan: it steps all active members of all active
  components of all participating chunks together in global ticker order (lockstep pre-check
  `canTick` then one `tickOnce` each), uses virtual time through `ReplayContext`, skips quiescent
  components, settles rejected components fail-closed, and normalizes participating hopper
  `lastTickTime` to `liveTime` before and after replay (including fully quiescent components).
- **`Journal`** provides the Stage 2 write-ahead transaction log. A multi-chunk batch writes and
  fsyncs an INTENT record (before block-entity state and every participating ledger) before any
  inventory mutation, then fsyncs a COMPLETE record with the after-state and target ledgers before
  advancing progress. Chunk NBT saves carry an `offlineprogression:journal` marker listing applied
  transaction ids; a later chunk load durably ACKs the marker and retires the transaction only
  after every participating chunk has ACKed. On load, pending COMPLETE transactions roll forward
  and INTENT-only transactions roll back by exact block-state/block-entity NBT overwrite, making
  recovery idempotent and preventing duplication or loss across crashes. Corrupt, truncated,
  unknown-version or otherwise incomplete journal data fails closed: replay is disabled and the
  journal file is left untouched for manual recovery.
- **Virtual time:** `ReplayContext` scopes a virtual tick per world/thread; `WorldTimeMixin`
  overrides `World#getTime()` during replay so vanilla hopper ticking writes/compares virtual
  `lastTickTime` values. Replay tick `k` runs with time `liveTime + 1 + k`; hoppers conceptually
  start at `liveTime`, matching vanilla hopper ordering/cooldown adjustments without comparing
  absolute `lastTickTime` as persisted state.
- **Epoch tracking (schema 3):** `captureEpoch`/`snapshotEpoch` now include supported passive
  inventory containers and all tickable block entities alongside replayable handlers, so newly placed
  containers/machines cannot become part of an already-frozen epoch. Schema-3 epochs are complete;
  legacy schema-0/1/2 epochs load as incomplete and reject connected components while still allowing
  isolated furnace-family/brewing replay.
- **Diagnostics/reporting:** added `Diagnostics.rejectedChunks`, `/offline status rejectedChunks`,
  and `ProgressReporter.chunksRejected` / per-chunk rejected outcome. Multi-chunk diagnostics count
  each drained chunk's debt once while every participant ledger is settled or re-queued together.
- **New accessors/mixins:** `HopperBlockEntityAccessor` (`lastTickTime`, `transferCooldown`),
  `DoubleInventoryAccessor` (`first`, `second`), `LootableContainerBlockEntityAccessor`
  (`lootTableId`, `lootTableSeed`), `WorldAccessor` (block-entity ticker lists),
  `WorldTimeMixin`, and `BrewingStandBlockEntityAccessor.slotsEmptyLastTick`.
- **Test-only differential harness:** `src/difftest` + `difftestServer` run configuration (not part
  of the production JAR). It builds identical multi-chunk setups in two arms, ticks one arm with
  vanilla tickers and the other through the production replay engine, and compares exact canonical
  state across every arm chunk. It also simulates disk saves, process loss, chunk-load recovery,
  crash injection at every journal stage, and corrupt/incomplete journal files.

### Implemented mechanics (verified by differential tests)

- Hopper → furnace/smoker/blast-furnace/brewing-stand input and fuel slots.
- Furnace-family/brewing-stand → hopper output.
- Hopper chains, including hopper → hopper cooldown interactions (`lastTickTime`/`transferCooldown`),
  forward and reverse block-entity creation orders, zero and non-zero cooldown offsets.
- Hopper ↔ single chest, trapped chest, barrel, and double chest, including double chests whose two
  halves are in different chunks.
- Cross-chunk components: hopper → chest/barrel/trapped chest in a neighbouring chunk, hopper chains
  spanning 3+ chunks, cross-chunk furnace input/fuel/output lines, multiple machines/containers
  across boundaries, and mixed cooldown states across chunk boundaries.
- Multiple interacting hoppers/machines in one component/chunk, mixed active and quiescent
  components, and all-quiescent chunks.
- Blocked output containers/hoppers and blocked hopper chains (no transfer occurs; exact state kept),
  including a blocked cross-chunk destination (quiescent multi-chunk settlement).
- Fresh brewing stand transient `slotsEmptyLastTick` refresh, furnace mid-batch quiescence, and
  brewing stand auto-refuel then quiescence.
- Virtual time/cooldown behavior: hopper cooldown delay, hopper-to-hopper insertion cooldown
  adjustment, and replay hopper `lastTickTime == liveTime` after replay.
- Durable journal behavior: crash injection after INTENT, after ticks before COMPLETE, after
  COMPLETE before progress, after progress before marker registration, after the first chunk ACK,
  and before RETIRE; repeated restart/recovery; partial chunk saves; corrupt/truncated/bad-CRC/bad-
  header/duplicate/unknown/RETIRE-before-ACK journal files fail closed without applying an overlay
  or discarding the file.
- Epoch/replacement edge cases: legacy incomplete epoch rejects connected components but allows
  isolated furnace replay; unsupported tickables reject; new containers after epoch reject; new
  machines after epoch are skipped while old components still replay; furnace→smoker replacement
  forfeits isolated / rejects connected; partial ledger persistence and resume after simulated
  restart.
- Exact differential comparison requires block states and block-entity NBT (inventories, furnace
  progress/fuel/`RecipesUsed`, brewing progress/fuel, hopper `TransferCooldown`, etc.) to match
  after stripping only `x/y/z` tags. Hopper `lastTickTime` is intentionally normalized to `liveTime`
  and asserted separately rather than compared as an absolute timestamp.

### Unsupported / rejected configurations

Because the ledger is per-chunk, validation is **fail-closed for the whole chunk**: if any component
that contains at least one epoch-eligible tickable member is unsupported or unreplayable, the chunk
is rejected before any member is ticked, remaining owed downtime is forfeited once, and
`rejectedChunks`/`unhandledChunks` are incremented. Components with zero epoch-eligible tickables
are ignored. Rejected cases include:

- unsupported tickable block entities (e.g. beacon, conduit, modded tickers), modded furnace-family
  or brewing-stand subclasses, custom blocks hosting supported block entities, and hoppers not
  matching the exact vanilla class/type/block;
- disabled hoppers, redstone-powered hoppers, loot-table hoppers, and chunks with scheduled block
  or fluid ticks;
- unsupported inventory endpoints (`InventoryProvider` blocks such as shulker boxes, other vanilla
  or modded inventories), loot-table chests/barrels/hoppers, orphan or mismatched double-chest
  halves, missing/removed/mismatched endpoint block entities, including when the endpoint is in a
  neighbouring chunk;
- a required participating chunk that is unavailable/not loaded or not block-ticking (never
  force-loaded during discovery or replay), a participating chunk with scheduled block/fluid ticks,
  and a participating chunk whose ledger is missing or not baselined;
- entity inventories in a hopper endpoint area (e.g. chest minecarts) and item entities in a
  hopper input area when no block inventory exists;
- components containing a non-epoch tickable or passive member, newly placed containers after epoch
  capture, replaced block entities whose type no longer matches, and connected components backed by
  an incomplete legacy schema-0/1/2 epoch;
- corrupt/incomplete journal data (bad header magic/version/high-water, truncated header or record,
  bad length/CRC, duplicate transaction id, unknown record type, RETIRE before all ACKs). Replay and
  recovery are disabled fail-closed and the journal file is left untouched.

Stage 3 and Create connected-component replay are explicitly out of scope and not implemented.

## How it works

### Time model: downtime-only progress

Only **server downtime** counts as offline progress. Time passing while the server is running does
not progress chunks that are unloaded or non-block-ticking (deliberate downtime-only model; the only
configurable cap is the maximum credited offline duration, see Configuration).

```
now() = overworld.getTime() + offset
```

- `offset` accumulates **only** downtime (computed at server start, capped by `maxOfflineMinutes`) and
  synthetic `/offline simulate` ticks (also capped). Online play never increases `offset`, whether
  the chunk is loaded, unloaded or frozen.
- Stored inside the world at `<world>/data/offlineprogression/clock.json`, written atomically
  (temp file in same dir + `FileChannel.force(true)` + `ATOMIC_MOVE`). Layout is versioned:
  `"version": 1` plus `offset`, `enabledSince`, `lastRealMillis`, `lastGameTime`.
- On `SERVER_STARTED`:
  ```
  realElapsedTicks = max(0, (realNow - lastRealMillis) / 50)
  recovered        = max(0, gameTime - lastGameTime)   // ticks already present in gameTime
  rawDowntime      = max(0, realElapsedTicks - recovered)
  downtime         = min(rawDowntime, config.maxOfflineTicks())   // 0 when maxOfflineMinutes = 0
  offset          += downtime
  ```
- `/offline simulate <minutes>` calls `SimClock.addTicks(minutes * 1200)`, which applies at most
  `maxOfflineTicks()` (with an overflow guard) and reports requested vs applied ticks.
- Saved on `BEFORE_SAVE` (save-all / autosave / shutdown), `SERVER_STOPPING`, and immediately after
  loading, initializing or adding synthetic ticks.
- Missing file -> fresh clock (`enabledSince = gameTime`, zero catch-up), written with version 1.
- Legacy unversioned clock JSON (pre-versioning file with valid fields) is adopted as-is and rewritten
  with `"version": 1` on load.
- Corrupt JSON, missing/wrong-typed/out-of-range fields, or an unknown version (anything other than 1)
  -> loud error log, reset clock (`offset = 0`, `enabledSince = gameTime`) and zero catch-up for that
  start (fail closed). System clock backwards -> zero downtime.

### Per-chunk ledger (`ChunkLedger`)

Each chunk entry has two persisted counters plus a persisted typed epoch snapshot:

- Chunk NBT root keys (schema version 3; vanilla `LastUpdate` is left untouched - in 1.20.1 it is
  write-only, but repurposing it buys nothing):
  - `offlineprogression:ledger_version` (int) = `3` (a frozen *incomplete* legacy epoch is kept at
    `2` so a later reload cannot mistakenly treat it as a complete schema-3 snapshot)
  - `offlineprogression:stamp` (long)
  - `offlineprogression:offset_seen` (long)
  - `offlineprogression:epoch` (list of `{pos: long, type: string}`), written **only when non-empty**;
    an empty epoch removes the key. Absent key with a schema-3 version means a known-empty snapshot.
  - `offlineprogression:journal` (`{journal: long, tx: [long]}`) written only when this chunk's saved
    state carries the target of one or more pending journal transactions. It is the durable proof
    used by the next load to ACK those transactions.
  The counters are written atomically with the chunk and counted in `stampsWritten`.
- `stamp`: clock-domain time up to which the chunk's state is accounted for (`debt = now() - stamp`
  is diagnostic only).
- `offsetSeen`: clock offset (accumulated downtime) already accounted for this chunk. The payable
  offline time is `owed = clock.offset() - offsetSeen`.
- **Live ticking** (Mixin at TAIL of `World#tickBlockEntities`, gated on `tickManager.shouldTick()`
  and `world.shouldTickBlocksInChunk(pos)`) advances `stamp` by 1 per tick and never touches
  `offsetSeen`. Online time therefore never creates or pays downtime debt, even while unloaded. Stamp
  advances alone do **not** mark the chunk dirty or trigger a save.
- **Replay** pays one owed tick per replayed tick: `stamp += done`, `offsetSeen += done`. When
  `offsetSeen >= offset` the chunk settles to `stamp = now`, `offsetSeen = offset`. Every ledger
  change (`offsetSeen` or epoch) calls `markLedgerDirty` and `chunk.setNeedsSaving(true)`.
- **Quiescent / unsupported settlement:** a chunk whose components are all quiescent settles
  the remaining `owed` in one step without replaying ticks (`fastForwardedTicks += owed`); a chunk
  with no epoch-eligible component forfeits the remaining `owed` once
  (`forfeitedTicks += owed`, `unhandledChunks++`). A rejected chunk (see Stage 0/1 fail-closed
  rules) forfeits its remaining `owed` once (`forfeitedTicks += owed`, `rejectedChunks++`,
  `unhandledChunks++`) before anything is ticked. All three change `offsetSeen` and therefore mark
  the chunk ledger-dirty so the settled ledger is persisted even if the chunk unloads before the
  next save.
- **Drain with `owed == 0`**: settles `stamp = now` if it differs (absorbing online time spent
  unloaded / non-block-ticking), dequeues. Stamp-only, so it does **not** dirty the chunk. No paid /
  fast-forward / forfeit counters move.
- **Baseline (fail closed)**: missing or pre-install stamp, a chunk from an older mod version
  without `offset_seen` (`offsetSeen` sentinel `-1`), clock reset (`stamp < enabledSince`,
  `stamp > now`, `offsetSeen > offset`) or a corrupt/unsupported ledger -> set `stamp = now`,
  `offsetSeen = offset` in memory, no replay and no counters. Baselines in `onChunkLoad`/drain are
  not eagerly saved: if nothing else saves the chunk it simply baselines again next time (still no
  debt), and any other save serializes the current values. A valid load with `offsetSeen == offset`
  settles `stamp = now` without dirtying. (A chunk whose ledger NBT is corrupt/unsupported is
  baselined and counted in `ledgerCorruptReads`, and repaired on its next save.) Schema-3 chunks
  with no epoch key load as a complete empty epoch; schema-0/1/2 chunks load with an incomplete
  epoch and therefore reject connected/hopper-aware components while still allowing isolated
  furnace-family/brewing replay.
- **Save path:** only chunks whose `offsetSeen` or epoch actually changed are tracked in the
  per-world `dirty` set and marked `ledgerDirty`. At `BEFORE_SAVE` and `SERVER_STOPPING`,
  `markDirtyLedgers(server)` sets `setNeedsSaving(true)` only on those ledger-dirty entries that are
  currently loaded and increments `ledgerDirtyMarks`; entries whose chunk is not loaded drop the flag
  (that chunk was already marked dirty when the ledger changed, so vanilla saved it on unload).
  `writeStamp` writes the ledger keys on every serialization (including initial generation), clears
  `ledgerDirty` for that chunk and removes it from the dirty set. Because vanilla also
  background-saves dirty loaded chunks (up to 20 per tick with a 10 s per-chunk throttle), many
  ledger-dirty chunks are persisted without reaching `BEFORE_SAVE`; `ledgerDirtyMarks` therefore
  counts only explicit pre-save dirty marks, while `stampsWritten` counts every ledger serialization.
  Partial payments survive crash/restart; the remaining `owed` is paid on the next start.
- `ChunkSerializer.serialize` inject is wrapped in `try/catch(Throwable)` and never rethrows
  (`ChunkMap#save` clears `needsSaving` before serializing).

### Per-BE epoch snapshot (typed and persisted)

- Each ledger entry stores a sorted array of `EpochEntry(long pos, Identifier type)` for the
  block entities present in the chunk when its epoch was captured (`pos = BlockPos.asLong()`,
  `type = Registries.BLOCK_ENTITY_TYPE.getId(be.getType())`, skipping entries whose type id is
  null). **Schema 3** snapshots every supported replayable block entity (furnace family, brewing
  stand, vanilla hopper), supported passive inventory block entity (single/trapped/double chest,
  barrel), and any block entity that currently has a block-entity ticker. Captured from
  `WorldChunk#getBlockEntities()` in `CatchupService.captureEpoch` (Fabric `CHUNK_LOAD`);
  persisted block entities are present on a fresh load from chunk NBT. Passive inventories are
  therefore covered by the epoch even though they are never ticked.
- **Eligibility requires both position and type id to match.** A machine or hopper placed after
  downtime accrued (mid-catch-up or after `/offline simulate`) is not in the epoch, and a block
  entity replaced by a different type at the same position (e.g. furnace -> smoker) no longer
  matches. A connected component containing any non-epoch member (tickable or passive container)
  fails closed and rejects the chunk; an isolated non-epoch machine is skipped. If the epoch is
  null/empty or nothing matches -> no eligible component -> forfeit `owed`.
- **Epoch completeness:** schema-3 epochs are complete. Schema-0/1/2 epochs only covered the
  tickable handlers that existed then, so they load with `epochComplete = false`; isolated
  furnace/brewing components may still replay from them, but any connected/hopper-aware
  component requires a fresh complete schema-3 epoch (which requires no pending debt) and is
  otherwise rejected fail-closed.
- **Persistence:** `ChunkSerializerMixin` writes the epoch in the chunk NBT root compound under
  `offlineprogression:epoch` only when the entry has a **non-empty** epoch; an empty epoch removes
  the key (absent key with a schema-3 version therefore means a known-empty complete epoch). It is an `NbtList` of compounds `{pos: long, type: string}` (e.g.
  `{pos: 2759774226845636, type: "minecraft:furnace"}`), sorted by position then type. On
  `ChunkSerializer.deserialize` (HEAD), `readStamp` loads it only when the in-memory epoch is still null:
  within one server session the in-memory epoch is authoritative across same-session unload/reload
  (a reload may deserialize older chunk NBT and must not replace a newer frozen epoch); on a fresh
  server start the entry has no epoch yet and loads the persisted one. Malformed list, entry or type id = logged warning + `ledgerCorruptReads++` + empty incomplete epoch
  (fail closed). Legacy schema-0/1/2 chunks load with an incomplete epoch; an incomplete legacy
  epoch frozen while debt is pending is persisted with schema version 2 so a reload does not
  relabel it as complete. Legacy schema-1 chunks may contain an empty epoch list; it is removed on
  the next rewrite.
- **Preservation while catch-up is pending:** `captureEpoch` at `CHUNK_LOAD` snapshots the live
  chunk unless the entry already has a non-null epoch **and** unpaid owed is still pending
  (`0 <= offsetSeen < offset`), in which case the persisted/frozen epoch is kept. If the clock is
  not ready yet (spawn chunks can load before `SERVER_STARTED`), a non-null epoch is kept and the
  decision is deferred to `refreshEpochs` on `SERVER_STARTED`.
- **`refreshEpochs(world)`** is called on `SERVER_STARTED` (after the clock loads), on
  `SERVER_STOPPING` and `BEFORE_SAVE` (before `markDirtyLedgers` + clock save), and by
  `/offline simulate <N>` **before** adding synthetic downtime. It skips active chunks with unpaid
  owed (`0 <= offsetSeen < offset`, keeping their frozen epoch) and re-snapshots all other active
  chunks. `updateEpoch` marks the chunk ledger-dirty only when the persisted epoch actually changed
  (old or new epoch non-empty); null/empty -> empty is kept in memory without dirtying.
- **Known limitations:** epoch identity is `(position, block entity type)`, so replacing a block
  entity with a **same-type** block entity at the **same position** during the catch-up window is
  still indistinguishable; likewise, inserting/changing items in an epoch-eligible machine during the
  window is not detected (the original machine is still the one that gets credit). Legacy chunks
  with no persisted epoch are rejected for connected components; isolated machines fall back to a
  live snapshot on first load after upgrade.

### Catch-up engine (`CatchupService`)

- Queue keyed by dimension; entries deduped via `Entry.queued`. Only
  `(dimension, ChunkPos.toLong())` is retained across unload/reload (the entry itself stays in the
  ledger for pending serialization).
- Drained on Fabric `END_WORLD_TICK` for each world (also while `/tick freeze` is active):
  - budget: 4096 ticks per world tick, 128 ticks per chunk visit, 2 ms soft wall deadline checked
    between visits, at most 64 productive chunk visits (paid, fast-forwarded or forfeited) per call.
  - readiness gate: `world.shouldTickBlocksInChunk(pos)` **and** all 3x3 chunks loaded at
    `ChunkStatus.FULL` using non-loading `getChunk(..., FULL, false)`.
  - not ready -> parked in a per-world `deferred` list with `retryAt = gameTime + 20` and promoted
    back once game time passes `retryAt`. Keeping unready chunks out of the active queue prevents
    the non-block-ticking border ring around the loaded area from starving ready chunks.
  - per visit `ComponentPlanner` scans the chunk's block entities and builds connected components
    (hoppers linked to their input/output endpoints, machines, supported chests/barrels, and
    double-chest halves). Components with zero epoch-eligible tickable members are ignored. Every
    component that contains an epoch-eligible tickable member is validated **as a whole**; any
    invalid/unsupported member, non-epoch member, unavailable/not-ready participating chunk,
    entity/item inventory in a hopper interaction area, scheduled block/fluid tick in a
    participating chunk, or incomplete legacy epoch causes the whole participating cluster to be
    rejected fail-closed before any member is ticked (remaining `owed` is
    forfeited once, `rejectedChunks++`, `unhandledChunks++`, recorded as a `rejected` chunk
    outcome). Otherwise the chunk is `NONE` (no eligible components -> settle + forfeit),
    `QUIESCENT` (all components quiescent -> settle + `fastForwardedTicks += owed`), or `ACTIVE`.
  - **Component-wide quiescence:** a component is quiescent only when all of its hoppers have
    `transferCooldown == 0` and cannot insert/extract or hand off to another hopper, and all
    machine members are individually quiescent (furnace `canAcceptRecipeOutput`-style check,
    brewing stand `canCraft`/auto-refuel/`slotsEmptyLastTick` check). One component is never
    fast-forwarded while another member of the same component can still interact with it;
    independent quiescent components in the same chunk can be skipped while an active component
    replays.
  - **Lockstep replay and ordering:** all active members of all active components in the chunk
    are stepped together in the global block-entity ticker order captured from
    `World.blockEntityTickers`/`pendingBlockEntityTickers` (via `WorldAccessor`). Before each step
    the engine calls `ReplayHandler#canTick` (pure, no mutation) for every active member; if any
    returns false (or throws), no member receives that step and chunk replay stops. Otherwise
    `tickOnce` is called exactly once on each active member for that step (each handler invokes
    the real vanilla ticker returned by the block). Every completed step is counted once
    (`done++`) and the ledger advances by exactly `done` (`stamp += done`, `offsetSeen += done`,
    `paidTicks += done`); there is no `min(done)` truncation or cap beyond the visit's `maxTicks`.
  - **Virtual time:** step `k` (0-based) runs inside `ReplayContext.begin(world, liveTime + 1 + k)`;
    `WorldTimeMixin` redirects `World#getTime()` to that virtual tick for the replay thread so
    vanilla hoppers read/write virtual `lastTickTime` values and compute hopper-to-hopper cooldown
    adjustments exactly as in live vanilla ticking. Participating hoppers are conceptually at
    `liveTime` and are normalized back to `liveTime` in `finally` and before returning a
    quiescent chunk, so persisted/live state never retains virtual timestamps. Differential tests
    assert replay hoppers end with `lastTickTime == liveTime` (it is intentionally normalized,
    not compared as an absolute persisted value).
  - If `tickOnce` throws for one member, the step is still counted for the whole chunk (never
    re-run a tick that threw), the remaining active members still receive that step's tick,
    `handlerErrors` is incremented, and chunk replay stops after that step. An eligible component
    that could not advance at all (`ACTIVE` with `done == 0`) forfeits the remaining `owed`
    (`unhandledChunks++`).
  - an exception in `canTick` or a quiescence check logs, increments `handlerErrors`, and fails
    closed (step skipped / component treated as non-quiescent respectively).
  - the active list is built once per visit: a member that becomes quiescent mid-visit keeps
    receiving no-op ticks for the rest of that visit (safe for a furnace/hopper; up to 127
    trailing no-op ticks can be counted as paid) and is skipped as quiescent on the next visit.
  - readiness failures and unloaded entries never trigger chunk loading.

### Furnace replay (`FurnaceReplay`)

- **Type whitelist:** `supports` accepts only `BlockEntityType.FURNACE`, `BlockEntityType.SMOKER`
  and `BlockEntityType.BLAST_FURNACE` (exact type identity on an `AbstractFurnaceBlockEntity`).
  Modded subclasses that merely extend `AbstractFurnaceBlockEntity` (and may override the ticker or
  fields) are rejected. `isQuiescent` returns false for unsupported block entities.
- **Single-tick contract:** implements `ReplayHandler#canTick` (supports + not removed +
  `world.getBlockEntity(pos) == furnace` + block is a `BlockEntityProvider` + its ticker is
  non-null) and `tickOnce` (re-reads the block state, resolves the ticker via
  `BlockEntityProvider#getTicker(world, state, type)`, invokes `ticker.tick(world, pos, state,
  furnace)` once; throws `IllegalStateException` if the BE is no longer tickable).
- The block state is re-read every tick (the furnace flips `LIT` at burn start/end).
- Verified in 1.20.1 bytecode: `AbstractFurnaceBlockEntity#tick` reads no absolute time. Using the
  real tick preserves `RecipesUsed` (XP), fuel consumption, output merging and stack limits.
- **Quiescence test** (`isQuiescent`): with `burnTime == 0 && cookTime == 0` via the accessor mixin,
  the vanilla tick is a permanent no-op unless the furnace can ignite: no input, or no fuel /
  `getFuelTime(fuel) <= 0`, or no recipe match via the real `matchGetter` and
  `SingleStackRecipeInput`, or the output cannot accept the recipe result. `canAcceptRecipeOutput`
  is mirrored from 1.20.1 bytecode, including `furnace.getMaxCountPerStack()` and
  `output.getMaxCount()` / `result.getMaxCount()` checks; slot indices 0/1/2 are hardcoded because
  the protected constants are not accessible from the handler package.
- Quiescence is re-checked at each drain visit, and one visit replays up to 128 ticks without
  stopping mid-batch. A furnace that becomes quiescent inside a batch can therefore have up to
  ~127 trailing no-op ticks counted as `paidTicks` before a later visit detects quiescence and
  fast-forwards the rest. `paidTicks + fastForwardedTicks` still equals the accounted downtime.
- Not replay-safe: `BeaconBlockEntity` (`world.getTime() % 80`), `ConduitBlockEntity` (`getTime()`).
  Create needs its whole connected kinetic component replayed and packet/sound suppression; this is
  out of scope for the current mod (Phase 0 research only; see the end of this document).

### Brewing stand replay (`BrewingStandReplay`)

- **Safety gate:** `supports` accepts only the exact vanilla `BrewingStandBlockEntity` class with
  `BlockEntityType.BREWING_STAND`. `isQuiescent`, `canTick` and `tickOnce` additionally require the
  block at the position to be the exact vanilla `BrewingStandBlock` class; custom blocks hosting a
  vanilla brewing stand BE are rejected/forfeited, never fast-forwarded. Modded subclasses and custom
  block entity types are rejected.
- **Single-tick contract:** same as the furnace handler: `canTick` mirrors supports + not removed +
  `world.getBlockEntity(pos) == stand` + block is a `BlockEntityProvider` + its ticker is non-null;
  `tickOnce` re-reads the block state (the stand flips `has_bottle_0..2`) and calls the ticker
  returned by `BrewingStandBlock#getTicker`, which returns the vanilla ticker only on the server for
  `BlockEntityType.BREWING_STAND`.
- Verified in 1.20.1 bytecode: `BrewingStandBlockEntity#tick` reads no absolute time. It only uses
  `brewTime`, `fuel`, inventory slots 0-4, the world's `BrewingRecipeRegistry`, transient
  `slotsEmptyLastTick`, writes the bottle block-state properties and `markDirty`, emits world event
  1035 on craft, and spawns recipe remainders via `ItemScatterer.spawn` (no vanilla brewing
  ingredient has a remainder, so vanilla replay spawns no items).
- **Quiescence test** (`isQuiescent`, `brewTime`/`fuel`/`slotsEmptyLastTick` via
  `BrewingStandBlockEntityAccessor`): only called for otherwise-idle components where `brewTime == 0`,
  auto-refuel is impossible (`fuel > 0` or slot 4 is not `minecraft:blaze_powder`), and not
  (`fuel > 0` and `canCraft`). The handler also mirrors the vanilla transient
  `slotsEmptyLastTick[0..2]` refresh: on a freshly constructed stand the field is `null` until
  its first vanilla tick, so the handler conservatively reports non-quiescent (the first replay
  batch lets the real ticker initialize/refresh it) and validates it thereafter. `canCraft` is
  mirrored from bytecode: non-empty ingredient in slot 3, `registry.isValidIngredient(ingredient)`,
  and at least one potion slot 0-2 where `registry.hasRecipe(potion, ingredient)`.
- **Important auto-refuel detail:** at `fuel <= 0` with blaze powder in slot 4 the vanilla tick
  consumes one powder and sets `fuel = 20` *even when nothing can be brewed*. A stand with blaze
  powder but no valid recipe is therefore not quiescent: it gets up to one 128-tick visit batch
  paid while the powder is consumed and Fuel is set, then the rest of the owed ticks are
  fast-forwarded. A stand with no fuel and no blaze powder is quiescent immediately.
- Batch caveat is the same as the furnace: a stand that becomes quiescent mid-visit can have up to
  127 trailing no-op ticks counted as `paidTicks` before a later visit fast-forwards the rest;
  `paidTicks + fastForwardedTicks` still equals the accounted downtime.

### Hopper replay (`HopperReplay`)

- **Safety gate:** accepts only the exact vanilla `HopperBlockEntity` class with
  `BlockEntityType.HOPPER` on a `HopperBlock` with a non-null vanilla ticker. Modded hoppers,
  custom blocks hosting vanilla hopper BEs, disabled (`enabled=false`) hoppers, powered hoppers,
  and loot-table hoppers are rejected; disabled or powered hoppers cause the component/chunk to
  be rejected fail-closed before any member is ticked.
- **Single-tick contract:** same as the furnace/brewing handlers; `tickOnce` re-reads the block
  state and invokes the real ticker returned by `HopperBlock#getTicker`. The vanilla ticker
  decrements `transferCooldown`, writes `world.getTime()` into `lastTickTime`, and when cooldown
  reaches zero and the hopper is enabled runs deterministic slot-order insert/extract against its
  output and input inventories. Hopper-to-hopper insertion adjusts the destination cooldown using
  both hoppers' `lastTickTime`, which replay reproduces through `ReplayContext` virtual time and
  global ticker ordering.
- **Component quiescence:** per-entity quiescence is deliberately fail-closed (`false`); the
  component planner evaluates the whole connected component (hopper cooldowns, extract/insert
  possibility, connected machines and containers). A hopper is never skipped or fast-forwarded in
  isolation from a machine/container it can still exchange items with.
- **Supported endpoints:** single/trapped/double chests (both halves in the same chunk), barrels,
  furnace family, brewing stands, and hopper-to-hopper chains. Input is the block above the hopper
  (plus item-entity pickup in vanilla, which replay rejects if item entities are present); output
  is the block the hopper faces. Every endpoint must have a matching, non-loot, supported vanilla
  block entity; endpoints in neighbouring chunks are resolved only when that chunk is already
  loaded and block-ticking, and are never force-loaded.

### Component planning and validation (`ComponentPlanner`)

- Builds an undirected graph of the chunk's tickable block entities, supported passive inventory
  containers, and double-chest halves connected by hopper input/output endpoints, following
  endpoints into loaded neighbouring chunks transitively. Each member gets its global
  block-entity ticker order from `World.blockEntityTickers` / `pendingBlockEntityTickers`.
- Validation is fail-closed per chunk: any component with at least one epoch-eligible tickable
  member is validated as a whole, and any failure rejects the entire chunk before ticking.
  Rejection reasons include duplicate/missing global tickers, missing/mismatched block entities,
  unsupported tickables or inventory endpoints, non-epoch component members, disabled/powered/
  loot-table hoppers, loot-table containers, unsupported/mismatched/orphan double chests,
  unavailable/unloaded/not-block-ticking participating chunks, scheduled block or fluid ticks in a
  participating chunk, entity inventories (e.g. chest
  minecarts) in a hopper interaction area, item entities in a hopper input area with no block
  inventory, unsupported/mismatched/orphan double chests, scheduled block or fluid ticks in the
  chunk, and connected components backed by an incomplete schema-0/1/2 epoch.
- Components with no epoch-eligible tickable member are ignored (their debt still settles through
  the existing no-eligible-component forfeit path). A chunk containing only such components is
  treated as having no eligible components.

### Developer catch-up log (`ProgressReporter`)

Enabled by default in this development build (`developerLog` / `developerLogDetails` in the config
file, also toggled with `/offline devlog`). One report episode
accumulates across drains of a catch-up run and is emitted when all dimensions are idle, when a
drain makes no productive progress (stalled), after a 200-tick game-time timeout, on a no-data
startup grace of 100 ticks, or when `/offline catchup` flushes.

- **Chat output:** a short 4-line summary first, then optional per-chunk details (default on;
  toggled with `/offline devlog details on|off`). Chat details are capped for readability at 12
  chunks per episode and 8 block-entity events per chunk, with `... more` notes. Online players get
  the lines immediately; if nobody is online yet (integrated server startup), the lines are kept
  and delivered to the first player to join (`ServerPlayConnectionEvents.JOIN`).
- **Server log:** the summary is logged at INFO when the developer log is enabled; the capped
  per-chunk detail lines are logged at DEBUG. This keeps headless runs traceable.
- **Summary content:** offline time (credited ticks as a duration, plus real elapsed ticks,
  recovered ticks and synthetic ticks), ticks owed/processed with paid/fast-forwarded/forfeited
  breakdown, chunk outcomes (paid/quiescent/forfeited/rejected/errors) with ticks per handler id,
  total processing elapsed ms, and remaining debt (ticks and chunks) from the live ledger.
- **Per-chunk details:** chunk outcome, owed/paid/fast-forwarded/forfeit ticks, elapsed ms, and
  per-block-entity events: `skipped` (removed / not in epoch / quiescent), `unsupported` (no
  handler), `failed` (canTick=false, canTick threw, tick threw, or chunk replay exception with the
  exception simple name), and `replayed Nt` with handler id.
- Toggle commands: `/offline devlog [on|off]` and `/offline devlog details [on|off]`. They persist to
  `developerLog` / `developerLogDetails` in the config file and survive restarts (see Configuration).

### Mixins

| Mixin | Target (Yarn 1.20.1) | Purpose |
|---|---|---|
| `ChunkSerializerMixin` | `ChunkSerializer#serialize(ServerWorld, Chunk)` at RETURN | write `offlineprogression:ledger_version`, `offlineprogression:stamp`, `offlineprogression:offset_seen`, and `offlineprogression:epoch` when non-empty |
| `ChunkSerializerMixin` | `ChunkSerializer#deserialize(ServerWorld, PointOfInterestStorage, ChunkPos, NbtCompound)` at HEAD | read the ledger keys and persisted epoch into the ledger |
| `WorldMixin` | `World#tickBlockEntities()` at TAIL | advance live stamps for loaded, block-ticking chunks |
| `WorldTimeMixin` | `World#getTime()` at HEAD (cancellable) | return replay virtual time while a `ReplayContext` scope is active on the current thread |
| `WorldAccessor` | `World` (`blockEntityTickers`, `pendingBlockEntityTickers`) | read global block-entity ticker order for component planning |
| `AbstractFurnaceBlockEntityAccessor` | `AbstractFurnaceBlockEntity` (`burnTime`, `cookTime`, `matchGetter`, `getFuelTime`) | quiescence check |
| `BrewingStandBlockEntityAccessor` | `BrewingStandBlockEntity` (`brewTime`, `fuel`, `slotsEmptyLastTick`) | quiescence check / transient refresh validation |
| `HopperBlockEntityAccessor` | `HopperBlockEntity` (`transferCooldown`, `lastTickTime`) | component quiescence and hopper time normalization |
| `DoubleInventoryAccessor` | `DoubleInventory` (`first`, `second`) | validate/read both halves of a double chest endpoint |
| `LootableContainerBlockEntityAccessor` | `LootableContainerBlockEntity` (`lootTableId`, `lootTableSeed`) | reject loot-table chests/barrels/hoppers |

Fabric API events: `SERVER_STARTED`, `SERVER_STOPPING`, `SERVER_STOPPED`, `BEFORE_SAVE`,
`CHUNK_LOAD`, `CHUNK_UNLOAD`, `END_WORLD_TICK`, `CommandRegistrationCallback`,
`ServerPlayConnectionEvents.JOIN` (deliver pending reports to the first joining player).

## Configuration

User config lives at `<gameDir>/config/offlineprogression.json` (dedicated server:
`<serverDir>/config/offlineprogression.json`; singleplayer: `.minecraft/config/...`). It is loaded at
mod init and reloaded at `SERVER_STARTED`, so edits made while the game is closed (or before opening
another world in the same JVM) apply on the next world start.

```json
{
  "version": 1,
  "maxOfflineMinutes": 1440,
  "developerLog": true,
  "developerLogDetails": true
}
```

| Field | Default | Range / meaning |
|---|---|---|
| `version` | `1` | Config schema version. A missing version is an older compatible file (migrated and rewritten). A newer version (> 1) logs an error and uses defaults **without overwriting** the file. |
| `maxOfflineMinutes` | `1440` (24 h) | `0..525600` (up to 1 year; `0` disables offline progress). Caps natural start-up downtime, `/offline simulate`, and `SimClock.addTicks` (ticks = minutes × 1200). |
| `developerLog` | `true` | Emit the catch-up summary to chat/server log. |
| `developerLogDetails` | `true` | Include capped per-chunk detail lines in chat. |

- The file is created with defaults on first start and written atomically (temp file + fsync +
  atomic move, never throws).
- Corrupt/unreadable JSON or a structurally invalid root (e.g. non-object root, non-numeric version):
  error log, original copied to `offlineprogression.json.corrupt`, defaults restored and saved.
  Wrong-typed individual fields (`maxOfflineMinutes`, booleans) log a warning and fall back to that
  field's default; numeric `maxOfflineMinutes` is clamped to `0..525600`.
- `/offline maxoffline <minutes>` and `/offline devlog ...` update the in-memory config and save the
  file immediately.

## Schema, migration and corruption handling

- **Ledger schema:** current version is `3` (`offlineprogression:ledger_version` int in each chunk's
  NBT root). Version 3 epochs include all supported tickable block entities **and** supported
  passive inventory block entities (chests/barrels), which makes connected-component eligibility
  complete. Version 2 was the previous tickable-only layout; versions 1/2 (and unversioned legacy
  data with `stamp > 0` and `offset_seen >= 0`) are adopted as-is and counted in
  `ledgerLegacyReads` when unversioned, but their epochs are loaded as **incomplete**: isolated
  furnace-family/brewing components may still replay, while connected/hopper-aware components are
  rejected fail-closed until a fresh schema-3 epoch is captured with no pending debt. A frozen
  incomplete legacy epoch is persisted with `ledger_version=2` so reloads do not mislabel it;
  everything else is rewritten with `ledger_version=3` on its next save, and legacy empty epoch
  lists are removed then. No catch-up is paid on upgrade by itself.
- **Missing/incomplete old data** (no positive stamp or no `offset_seen`) is treated as pre-install
  and baselined with no catch-up.
- **Corruption / unknown future schema:** unknown `ledger_version > 3`, wrong-typed version/stamp/
  `offset_seen` values, a non-list epoch, malformed epoch entries (missing/non-long `pos`,
  missing/non-string `type`), or an unparsable type id fail closed: warning logged,
  `ledgerCorruptReads++`, counters baselined (no replay, no fast-forward, debt forfeited for that
  load) and epoch treated as empty/incomplete (the machine gets no credit). The chunk is repaired
  with valid schema-3 data on its next save; a later catch-up works normally. A schema-3 chunk with
  no epoch key loads as a complete empty epoch (so containers/machines placed later cannot inherit
  old downtime across a reload).
- **Clock schema:** `"version": 1`. Unversioned legacy JSON is adopted and rewritten with version 1.
  Unknown version, corrupt JSON, missing/wrong-typed fields or out-of-range values fail closed:
  error logged and the clock is reset (`offset = 0`, `enabledSince = gameTime`) with zero catch-up.
- **Config schema:** `version: 1`; unversioned files are migrated on load; future versions fall back
  to defaults and leave the file untouched for the newer version.

## Save performance

Design goal: persist ledger state crash-safely without dirtying or re-serializing every loaded chunk
on every save.

- Chunks are marked ledger-dirty **only when `offsetSeen` or the epoch changes** (replay, settle,
  forfeit, baseline, block entity epoch added/removed/changed). Each such mutation calls
  `markLedgerDirty` and `chunk.setNeedsSaving(true)` immediately, so vanilla also saves it on unload
  or background auto-save even without an explicit save-all.
- Stamp-only movement (live ticks, `onChunkLoad` settle, drain with `owed == 0`, in-memory baseline
  in `onChunkLoad`/drain) does **not** dirty the chunk: the persisted `offsetSeen` remains correct and
  a stale persisted stamp never creates debt.
- At `BEFORE_SAVE` and `SERVER_STOPPING`, `markDirtyLedgers` only marks currently-loaded entries in
  the `dirty` set (`ledgerDirtyMarks++`); everything else is left untouched. `writeStamp` always
  writes the ledger keys on any serialization and clears the dirty flag, so a second flush with no
  ledger changes writes no additional ledger updates explicitly.
- **Vanilla interaction (verified via `javap` on 1.20.1):**
  `ServerChunkLoadingManager#unloadChunks(BooleanSupplier)` runs every tick and background-saves up
  to 20 dirty chunks per tick through `save(ChunkHolder)`, with a per-chunk 10 s throttle
  (`chunkToNextSaveTimeMs`). `/save-all flush` bypasses the throttle and force-saves remaining dirty
  chunks. Consequently ledger-dirty chunks are normally persisted by vanilla's background saver
  before `BEFORE_SAVE`; `ledgerDirtyMarks` only counts chunks that were still pending at an explicit
  save, and the first save of a freshly generated world serializes every loaded chunk anyway
  (`stampsWritten` counts those writes).
- Measured (P1/P2 in `test-saveperf.ps1`): fresh startup `ledgerDirtyMarks=0`; first flush wrote 49
  stamps for 49 active chunks; repeated flush and a flush after 1050 live ticks wrote 0 stamps / 0
  marks; after `/offline simulate 1` exactly the 25 settled chunks (1 furnace + 24 empty) were
  serialized (delta stamps = 25: 24 via vanilla background save and 1 marked at flush), 49 active
  chunks were not all dirtied; NBT confirmed `ledger_version=2`, `offset_seen=1200`, epoch only on the
  machine chunk; a flush 11 s later wrote 0 stamps / 0 marks; a zero-downtime restart read 81
  persisted stamps, paid 0, marked 0 ledger-dirty chunks, and a post-restart flush wrote 0 stamps.

## World lifecycle

- Verified on the dedicated server with repeated clean start/stop cycles (`test-lifecycle.ps1`):
  world creation -> save -> shutdown (exit code 0) -> reopen with zero downtime -> natural 60 s
  downtime -> clean stop -> three more zero-downtime restarts. No spurious catch-up, no ledger
  dirtying on startup, clock/chunk `offset_seen` stayed equal (`2876`), furnace state and
  `RecipesUsed` survived every cycle, config and versioned clock stayed valid.
- `SERVER_STOPPED` clears all session static state so an integrated server can open another world in
  the same JVM: `CLOCK.clear()`, `LEDGER.clear()`, `CATCHUP.clear()`, `REPORT.onServerStopped()`,
  `DIAG.reset()`. Session counters (stamps read/written/missing, legacy/corrupt reads, dirty marks,
  paid/forfeited, etc.) reset only at stop, because spawn chunks deserialize and read their ledgers
  before `SERVER_STARTED`.
- **Boundary:** the in-client "Save and Quit to Title" (integrated server shutdown/restart in the
  same client process) cannot be automated headlessly in this environment. Dedicated-server
  start/stop cycles cover world creation, saving, shutdown, reopen and restart, and the
  `SERVER_STOPPED` cleanup path is audited; in-client exit-to-menu was not runtime-tested.

## Commands

```
/offline status                   clock, per-world ledger counts, player chunk stamp/offsetSeen/owed, diagnostics
/offline simulate <minutes>       refresh BE epochs for chunks with no pending owed; offset += capped minutes * 1200; enqueue loaded chunks
/offline catchup                  enqueue loaded chunks and drain immediately (50 ms / 50M tick budget), flush report
/offline config                   show maxOfflineMinutes / maxOfflineTicks / developer log settings and config file path
/offline maxoffline [minutes]     show or set max offline duration in minutes (0..525600, 0 disables); persists to config
/offline devlog                   show developer log and per-chunk details state
/offline devlog on|off            enable/disable the developer catch-up report (default on in this dev build); persists to config
/offline devlog details on|off    show/hide per-chunk detail lines in chat (default on); persists to config
```

`status` per-world fields: `active`, `tracked`, `queued`, `loadedChunks`; for the player's chunk:
`stamp`, `offsetSeen`, `debt`, `owed`, `queued`, `blockTicking`.
`status` diagnostics: `stampsRead/Written/Missing`, `ledgerLegacyReads`, `ledgerCorruptReads`,
`ledgerDirtyMarks`, `liveTicks`, `paidTicks`, `fastForwardedTicks`, `forfeitedTicks`,
`unhandledChunks`, `rejectedChunks`, `handlerErrors`, `enqueuedChunks`, `drains`,
`drainMsTotal`, `drainMsWorst`. If `stampsRead`/`stampsWritten` stay 0 after save/reload, the
serializer mixin is not applied.

## Stage 0/1/2 verification (2026-12-22, Minecraft 1.20.1 dedicated server)

The test-only `difftest` source set runs a one-shot Fabric server harness via:

```
gradlew.bat runDifftestServer --console=plain
```

Report: `run-difftest/difftest-report.txt` (generated by the run). Latest run:
**`passed=69 failed=0`**, reference arm chunks `0,0..3,0`, replay arm chunks `0,-3..3,-3`. The
harness builds identical multi-chunk setups in the two arms, ticks the reference arm with the
vanilla block-entity ticker order (setting real world time as vanilla would), captures fresh epochs
for the replay arm via the production `onChunkLoad`/`captureEpoch` path, adds synthetic downtime
through `CLOCK.addTicks`, enqueues the chunks and drains the production `CatchupService`. It
compares exact canonical block states and block-entity NBT across every arm chunk (stripped only
of `x/y/z`), asserts replay hopper `lastTickTime == liveTime` when hoppers are present
(intentionally normalized rather than compared as a timestamp), checks diagnostics deltas
(`paid`/`fastForwarded`/`forfeited`/`rejected`/`unhandled`/`handlerErrors`/`enqueued`), and
includes sanity assertions that the reference arm actually changed state. Journal scenarios
simulate disk saves, process loss, chunk-load recovery and crash injection at every journal stage.

| Category | Tests | Result |
|---|---|---|
| Stage 1 differential (same-chunk hoppers/machines/containers/chains/cooldowns/quiescence/blocked) | 20 | all pass |
| Stage 1 fail-closed, epoch/schema, replacement | 14 | all pass |
| Stage 2 differential (cross-chunk hopper/furnace/container/double chest/chains/cooldowns/blocked) | 8 | all pass |
| Stage 2 cross-chunk fail-closed edge cases | 5 | all pass |
| Stage 2 journal crash/recovery/partial-save/compatibility/corruption | 17 | all pass |
| Existing-behavior regression checks in harness | 5 | all pass |

Stage 2 differential scenarios (8): two-chunk hopper transfer; three-chunk hopper chain;
cross-chunk furnace input/fuel/output; cross-chunk double chest; trapped chest and barrel across
chunks; blocked/full cross-chunk chest quiescent settlement; different cooldown order chains;
multiple furnace lines across chunks.

Stage 2 journal scenarios (17): crash injection after INTENT, after ticks before COMPLETE, after
COMPLETE before progress, after progress before ACK registration, after ACK write, and before
RETIRE; repeated restart/recovery idempotency; partial chunk save recovery; schema-3/malformed
marker compatibility; corruption suites for complete and INTENT-only journals (empty, truncated
header/record, bad header magic/version/high-water, bad record magic, bad length, bad CRC, unknown
record type, trailing garbage, duplicate tx id, RETIRE before ACK) verifying fail-closed state,
unchanged file bytes, retained queue and untouched ledgers/markers.

Stage 2 fail-closed edge cases (5): boundary hopper facing air remains local; cross-chunk double
chest accepts; boundary reverse hopper accepts as local; plus updated Stage 1 rejection cases
(shulker/entity inventories/new containers/new hoppers/incomplete epochs/scheduled ticks).

Differential scenarios (20): full hopper→furnace input/fuel + furnace→hopper→barrel/chest setup;
blocked output container with furnace; blocked full hopper chain; hopper-chain cooldown ordering
forward/reverse and zero cooldown forward/reverse; hopper cooldown delaying transfer; chest/
trapped chest/double chest/barrel variety; smoker, blast furnace, and brewing stand with hoppers
and chest/barrel; multiple machines in one component; mixed active/quiescent and all-quiescent
components; fresh brewing stand transient refresh then quiescence; furnace mid-batch quiescence;
brewing stand auto-refuel then quiescence.

Fail-closed / edge / persistence scenarios (19): legacy incomplete epoch rejects connected but
allows isolated furnace; ledger schema-3 roundtrip and dirty-only tracking; unsupported tickable
(beacon) and unsupported inventory endpoint (shulker); cross-chunk hopper output, double chest,
and external hopper targeting into the chunk; entity inventory (chest minecart and above hopper);
item entity in hopper input area; loot-table chest/barrel/hopper; new container after epoch;
new machine after epoch skipped while other components replay; furnace→smoker replacement
isolated (forfeit) and connected (reject); partial replay ledger persistence and resume after
simulated process restart.

Regression checks (5): `regression_isolated_furnace_replay`,
`regression_isolated_smoker_replay`, `regression_isolated_blast_furnace_replay`,
`regression_isolated_brewing_stand_replay`, and `regression_commands_and_config` (command
registration, config defaults/load/save, `maxoffline` cap and zero-disable, devlog/report
settings). The historical `.ps1`/`.sh` regression scripts referenced later in this document are
**not present in this workspace** and therefore were not re-run; regression verification for
this delivery was implemented in the harness/server run above instead.

Stage 2 cross-chunk replay and journaling were implemented, and Create integration was not added.

## Historical verification status (1.21.1, 2026-12-17)

> **1.20.1 port note (2026-12-19):** The detailed suites below are the original 1.21.1 results.
> After porting to 1.20.1 the port was re-verified on a dedicated 1.20.1 Fabric server
> (Yarn `1.20.1+build.1`, Loader `0.15.11`, Fabric API `0.87.0+1.20.1`, Java 17 runtime):
> clean build; clean startup/shutdown with no Mixin crash (`stampsRead=529`,
> `ledgerCorruptReads=0`); natural downtime catch-up on a furnace; `/offline simulate 1` on a
> brewing stand (3 water bottles + nether wart + blaze powder from `Fuel=0` -> 3 awkward
> potions, `Fuel=19`; also `Fuel=19` -> `Fuel=18` with one brew cycle); furnace, smoker and
> blast furnace catch-up (200-tick smelt, 800-tick fuel in smoker/blast furnace); quiescent
> brewing stand (ingredient present but no matching potion) was fast-forwarded without
> consuming fuel; `/offline status`, `catchup`, `config`, `maxoffline` and ledger persistence
> across stop/restart checked.

All results below were produced with the final built JAR
(`offlineprogression-0.1.0.jar`, SHA-256 `D6B2A125D22CF5404835A2B3680F0416664796B1C479E646539E4E5942200939`)
on a dedicated 1.21.1 Fabric server, flat world, with a force-loaded area. Unless noted, the world
is frozen (`/tick freeze`) and debt is added with `/offline simulate N` so tick counts are
deterministic. Vanilla values: coal burns 1600 ticks in a furnace and 800 ticks in a blast
furnace/smoker (their block entities halve fuel time), a smelt takes 200 ticks (100 in blast
furnace/smoker), so 9 coal with 64 raw iron in a furnace uses 8 coal (the 9th never ignites because
the input is empty), while a blast furnace/smoker uses 8 of 9 coal because fuel burns twice as fast.

### Production-readiness verification (all passed)

| Test | Suite | Observed |
|---|---|---|
| Config | `test-config.ps1` (G1-G3, 62 assertions) | defaults file created (`version=1`, `maxOfflineMinutes=1440`, devlog/details `true`); `/offline config`, `/offline devlog on/off`, `details on/off` persist to the config file and survive restart; suppressed summaries; corrupt config backed up to `.corrupt` with defaults restored; future `version` falls back to defaults and leaves the file untouched; `/offline maxoffline 5` caps `/offline simulate 10` to 6000 ticks with cap note and caps natural 2 h downtime (raw=144524 ticks) to 6000; `/offline maxoffline 0` disables both simulate and natural downtime; out-of-range `9999999` rejected without changing config |
| Save performance | `test-saveperf.ps1` (P1-P2, 38 assertions) | startup `ledgerDirtyMarks=0`, first flush writes 49 stamps for 49 active chunks, second flush +0/+0, 1050 live ticks + flush +0 stamps/+0 marks; after simulate 1: paid=1200, forfeited=28800 (24×1200), `handlerErrors=0`; exactly 25 settled chunks serialized (delta stamps=25; 24 auto-saved by vanilla background saver, 1 marked at flush), not all 49 dirtied; NBT: chunk(0,0) `ledger_version=2`, `offset_seen=1200`, epoch with the furnace, chunk(1,0) `ledger_version=2`, `offset_seen=1200`, `epoch=ABSENT`; flush after 11 s throttle wrote 0/0; zero-downtime restart read 81 stamps, paid/ff/forfeit 0, dirty marks 0, post-restart flush wrote 0 stamps; furnace state + `RecipesUsed` intact |
| Schema / migration | `test-schema.ps1` (M1-M5, 83 assertions) | M1: world created by the pre-versioning legacy JAR (unversioned clock + chunk ledgers, 6 ingots already) adopted by the new JAR: `ledgerLegacyReads=81`, `ledgerCorruptReads=0`, no catch-up paid/ff/forfeit, clock rewritten with `version:1` and offset preserved, config created; next simulate paid 1200 and produced 6 more ingots (total 12, BurnTime kept burning), chunks rewritten as `ledger_version=2` with legacy empty epoch list removed. M2: chunk edited to `ledger_version=999` -> warn logged, `ledgerCorruptReads=1`, chunk baselined (paid=0, ff=0, no extra ingots), later simulate worked and chunk repaired to version 2. M3: string `stamp` -> warn, corrupt read counted, no replay, repaired to long stamp + version 2 on save. M4: epoch entry missing `type` -> warn, corrupt read counted, epoch empty, machine untouched (0 credit) and debt forfeited, later catch-up resumed. M5: clock `version` 999 -> error logged, clock re-initialized (`offset=0`, rewritten with version 1), no catch-up paid/ff, furnace not replayed |
| World lifecycle | `test-lifecycle.ps1` (L1-L6, 93 assertions) | L1 create world + simulate 1 + flush + clean stop (exit 0): paid=1200, 6 ingots, clock version 1/offset 1200, default config valid. L2 reopen zero downtime: read 81 stamps, paid/ff/forfeit 0, offset 1200, state and `RecipesUsed` intact, clean exit. L3 60 s natural downtime: downtime=1676 capped/paid exactly (ff=0 on active furnace, empty chunks forfeited 40224), offset 1200->2876, furnace ingots 6->14, clean exit. L4-L6 three further zero-downtime restarts: 0 paid/ff/forfeit, 0 dirty marks, no legacy/corrupt reads, offset stayed 2876 on disk, furnace state intact, final chunk `ledger_version=2`, `offset_seen == 2876`, epoch preserved, all exit codes 0 and no mod errors |
| Stress | `test-stress.ps1` (S1-S3, 863 assertions) | 9 forceloaded machine chunks (3×3 grid spaced 4 chunks apart, active=182 tracks/97 loaded chunks), 7 machines per chunk = 63 machines: furnace, blast furnace, smoker (64 input + 9 coal each), small furnace (1+1), quiescent no-fuel furnace, active brewing stand, quiescent no-fuel stand. S1 `/offline simulate 1440` = 24 h (1,728,000 ticks, no cap warning): `paid=116352` (9×12928), `fastForwarded=15435648` (9×1715072), forfeited 152064000 for 88 empty/unhandled chunks (accounted == (9+88)×24 h), `handlerErrors=0`, command-to-settled measured 4.08 s; all 63 machines exact (64 ingots/cooked beef, furnace 1 coal left, blast/smoker 1 coal left at 800-tick coal, small furnace 1 ingot, brewing stand 3 awkward potions + Fuel 19, quiescent machines untouched); clock offset 1,728,000; persisted chunk(0,0) schema 2, `offset_seen=1728000`, epoch with 7 entries including furnace/blast furnace/smoker/brewing stand. S2 restart with zero downtime: 0 paid/ff/forfeit, 0 dirty marks, 21 sampled machines intact; second 24 h simulate all quiescent: paid=0, `fastForwarded=15552000` (9×24 h), accounted, all 63 machines unchanged, clock offset 3,456,000. S3 another restart: 0 paid/ff/forfeit, 0 dirty marks, no legacy/corrupt reads, offset 3,456,000, 21 sampled machines intact, clean exits |

### Feature regression (all suites re-run against the final JAR on 2026-12-17)

| Suite | Assertions passing |
|---|---|
| `run-smoke.ps1` (fresh world: tests A/B/C + natural-downtime restarts) | 42 |
| `test-brewing.ps1` (B1 live-vs-replay parity, B2 quiescence, B3 crash mid-brew, B4 devlog toggles) | 51 |
| `test-hardening.ps1` (H1 lockstep/type whitelist, H2 typed epoch across unload/reload, H3 across restart) | 76 |
| `test-parity.ps1` (6000 live ticks vs replay byte-identical furnace NBT) | 10 |
| `test-crash.ps1` (12,000 ticks + 5 hard kills; 60 ingots, 4 raw iron, `BurnTime=760`, `CookTime=41`, drift 41, no double replay) | 21 |
| `test-clock.ps1` (missing, natural downtime, corrupt, future `lastRealMillis`) | 24 |
| `test-time-model.ps1` (online-unloaded pays 0, quiescence, mid-catch-up placement, epoch from NBT + natural downtime) | 87 |

### Earlier feature verification table

| Test | Setup | Observed |
|---|---|---|
| A single item | 1 raw iron + 1 coal; `/offline simulate 1` while frozen | `paidTicks=1200`, `fastForwardedTicks=0`; 1 iron ingot; `CookTime=0`, `BurnTime=401`, `RecipesUsed=...:1` |
| B fuel limited | reset to 1 raw iron + 1 coal; 24,000 more ticks | `paidDelta=1664` (13 batches of 128 until the coal burns out), `fastForwardedDelta=22336`, accounted 25,200; 1 ingot, `BurnTime=0`, `CookTime=0`, `RecipesUsed` still 1 |
| C bulk | reset to 64 raw iron + 9 coal; 36,000 more ticks | `paidDelta=12928`, `fastForwardedDelta=23072`, accounted 61,200; 64 ingots, 1 coal left, `BurnTime=0`, `CookTime=0`, `RecipesUsed ...:64` |
| D crash / idempotency | 12,000 ticks, then 5 hard kills after `save-all flush`; natural downtime zeroed | control 60 ingots, `BurnTime=801`, 4 raw iron; final 60 ingots, 4 raw iron, `BurnTime=760`, `CookTime=41` (41 live startup ticks across restarts); partial payments persisted, no double replay, no mod errors |
| E no chunk loads | `getTotalChunksLoadedCount()` before/after catch-up | `loadedChunks=49` before and after |
| F clock | fresh/missing clock; 5 min real downtime; truncated JSON; `lastRealMillis` in the future | offset 0 / downtime 6706 -> paid 1664 + fast-forwarded 5042 and 1 smelt / loud reset + offset 0 + no paid/ff / 0 downtime + no paid/ff |
| G live-vs-replay parity | `/tick rate 1000` + `/tick step 6000t` versus reset and `/offline simulate 5` while frozen | live path paid 0; replay path paid 6000; byte-identical furnace NBT: 30 ingots, 34 raw iron, 6 coal, `BurnTime=400`, `CookTime=0`, `RecipesUsed ...:30` |
| H time-model regression | four-session script (`test-time-model.ps1`) | see below |
| I mid-catch-up probe | `/offline simulate 50`, then place a second furnace in the same chunk while catch-up runs | new furnace untouched (64 raw iron, 9 coal, 0 ingots, `RecipesUsed {}`); old furnace fast-forwarded whole 60,000 debt (`paid=0, fastForwarded=60000`) |
| J hardening regression | `test-hardening.ps1`: H1 lockstep multi-BE chunk + all three vanilla furnace types; H2 persistent typed epoch across unload/reload with pending owed (same-position furnace -> smoker replacement + new furnace); H3 persistent typed epoch across server restart with pending owed | see below |
| K brewing stand | `test-brewing.ps1`: B1 live 1200 ticks vs replayed 1200 ticks; B2 quiescence (no fuel; blaze-only auto-refuel); B3 crash recovery mid-replay (24000-tick long brew, hard kills); B4 developer log toggles | see below |

Time-model regression sessions (all passed):

1. **Online-unloaded time pays 0**: furnace frozen in a far forceloaded chunk, chunk unloaded
   (`forceload remove`), gameTime ran +302 ticks online with the chunk unloaded; `offset=0`,
   `paidTicks=0`, `fastForwardedTicks=0`, `forfeitedTicks=0`; on reload the furnace still had its
   frozen pre-unload state (no replay) and live progression occurred only while loaded.
2. **Quiescence fast-forward**: four chunks in a loaded 9x3 area — no fuel, no input, full output,
   and a mixed chunk (1 raw+1 coal furnace + a no-fuel furnace); `/offline simulate 10` ->
   `paidDelta=1664` (only the active furnace, 13 batches), `ffDelta=46336`, total 48,000; all
   quiescent furnaces kept their exact NBT.
3. **Mid-catch-up placement gets 0 progress**: 60,000 debt with old furnace (64 raw + 9 coal);
   placing a new furnace in the same chunk during catch-up -> old furnace `paid=12928`,
   `ff=47072`, 64 ingots (1 coal left), new furnace 0 ingots / untouched; account total exactly
   60,000; no handler errors.
4. **Furnace placed before save/restart gets natural downtime credit**: frozen furnace with
   1 raw + 1 coal, `save-all flush`, stop, clock edited to 120 s real gap (downtime 3104) ->
   `paid=1664`, `fastForwarded=1440`, `paid+ff == downtime` exactly, 1 ingot with `RecipesUsed:1`,
   no handler errors. Confirms the epoch is captured from chunk NBT block entities on `CHUNK_LOAD`.

Hardening regression sessions (all passed):

1. **H1 lockstep / type whitelist:** one chunk holding five machines (2 furnaces, blast furnace,
   smoker, no-fuel furnace) receives `/offline simulate 1` while frozen. Ledger `paidTicks=1200`,
   `fastForwardedTicks=0`, `handlerErrors=0`. Both furnaces: 1 ingot, `BurnTime=401`, `CookTime=0`,
   `RecipesUsed=1`; blast furnace and smoker: 1 ingot / 1 cooked beef, `BurnTime=0`, `CookTime=0`,
   `RecipesUsed=1` (smoker/blast furnace consume coal at double speed, 800 ticks, then become
   quiescent); no-fuel furnace untouched.
2. **H2 typed epoch across unload/reload:** far area force-loaded at (10000,10000); old furnace in
   the distance-2 border chunk (627,627) (deferred, owed 1200 after `/offline simulate 1`). The
   furnace is replaced at the same position by a smoker and a new furnace is placed in the same
   chunk. Unload the far area (`forceload remove`, ledger `active` 74 -> 49; nothing paid), reload
   (`forceload add`, still deferred, nothing paid). Promote the border chunk
   (`forceload add 10040 10040`, frozen, repeated `/offline catchup`): preserved typed epoch contains
   only the old `minecraft:furnace` entry, so the smoker matches neither type nor the new furnace
   position -> target chunk NONE-forfeits 1200 plus its two empty-epoch ring neighbours 1200 each
   (`forfeitedDelta=3600`, `unhandledDelta=3`), `paidTicks=0`, `fastForwardedTicks=0`; smoker and new
   furnace untouched (`raw_iron=1`, `coal=1`, 0 ingots, `BurnTime=0`, `RecipesUsed={}`).
3. **H3 typed epoch across server restart:** old furnace F1 placed in border chunk (627,627) before
   the 1200-tick debt, F2 placed after. `save-all flush`, stop; persisted chunk NBT has
   `offlineprogression:epoch=[{pos=2759774226845636,type="minecraft:furnace"}]`,
   `offset_seen=0`, `stamp=44`; clock offset persisted at 1200 and `lastRealMillis` moved to the
   future so restart downtime is 0. After restart, while the chunk is still deferred: `paid=0`,
   `ff=0`, F2 untouched. Freeze + `forceload add 10040 10040` + repeated `/offline catchup`:
   preserved epoch replays F1 only -> `paidTicks=1200`, `fastForwardedTicks=0`, `handlerErrors=0`;
   F1 has 1 ingot, `BurnTime=401`, `CookTime=0`, `RecipesUsed=1`; F2 untouched. Its two ring
   neighbours forfeit 1200 each (`forfeitedDelta=2400`).

Brewing stand regression sessions (`test-brewing.ps1`, all passed on a dedicated 1.21.1 Fabric
server, flat world, frozen unless noted):

1. **B1 live-vs-replay parity:** 3 water bottles + 1 nether wart + 1 blaze powder, `Fuel=20`,
   `BrewTime=0`. Live `/tick rate 1000` + `/tick step 1200t` -> 3 `minecraft:awkward` potions,
   nether wart consumed, `Fuel=19`, blaze powder still 1, `BrewTime=0`, block state
   `has_bottle_0..2=true`, `paidTicks=0`. Reset to identical NBT and `/offline simulate 1` (1200
   ticks) -> `paid=512` (400 active ticks + 112 trailing no-ops in the last 128-tick batch),
   `fastForwarded=688`, accounted 1200, `handlerErrors=0`; replayed NBT byte-identical to live NBT
   and the same bottle block state.
2. **B2 quiescence:**
   - no-fuel stand (`Fuel=0`, `BrewTime=0`, water bottle + nether wart, no blaze powder):
     `paidDelta=0`, `ffDelta=1200`, state unchanged (potion still water, wart 1).
   - blaze-only stand (`Fuel=0`, `BrewTime=0`, slot 4 blaze powder, nothing brewable):
     `paidDelta=128` (one 128-tick batch; the tick consumes one powder and sets `Fuel=20` even with
     nothing to brew), `ffDelta=1072`, accounted exactly 1200; final `Fuel=20`, blaze powder 0,
     `BrewTime=0`, potion slots empty; `handlerErrors=0`.
3. **B3 crash recovery mid-replay:** mid-brew fixture `BrewTime=30000`, `Fuel=20`, 3 water bottles +
   nether wart + blaze powder; `/offline simulate 20` = 24000 ticks (never reaches `BrewTime` 0).
   - control uninterrupted: `paid=24000`, `ff=0`, `BrewTime=6000`, ingredients unchanged.
   - crash phase: partial replay observed (`paid` at 640, `BrewTime=27696`), then
     `save-all flush` + hard kill; two restart/kill cycles (natural downtime zeroed via
     `lastRealMillis` +1 h), then final restart settles remaining debt. Cycle 2 session paid 15936
     (remaining offline ticks); final `BrewTime=5975` — exactly 24000 offline ticks plus 25 live
     startup ticks that ran on the stand before `/tick freeze` landed (control had 0 because the
     stand was placed after freeze). Ingredients/potions match control; no double replay of the
     partially persisted ticks; no mod errors.
4. **B4 developer log toggle:** summaries logged for simulated catch-ups; `/offline devlog off`
   suppresses new summaries; `on` restores them; `/offline devlog details off` reports
   `(per-chunk details: off)` and summaries still emit; `on` restores details.

Developer catch-up log summary format (from a simulated catch-up):

```
[OfflineProgression] Offline time: 1m 0s (1200 credited ticks; real=0 ticks, recovered=0, synthetic=1200 ticks)
[OfflineProgression] owed=58800 ticks, processed=58800 (paid=0, fast-forwarded=1200, forfeited=57600)
[OfflineProgression] chunks=49 (paid=0, quiescent=1, forfeited=48, errors=0), handlers: none
[OfflineProgression] elapsed=0.0 ms, remaining debt=192000 ticks in 32 chunk(s)
```

Followed in chat (when details are on) by `per-chunk details:` lines with chunk outcome, owed /
paid / ff / forfeit / elapsed and per-BE events (`skipped`, `unsupported`, `failed`, `replayed Nt`).

The first furnace tick is an off-by-one against naive arithmetic: `BurnTime` is decremented only if
the furnace was already burning at tick start. Starting from an unlit furnace, the first tick after
loading fuel ends with `BurnTime=1600` and `CookTime=1`. Starting from `BurnTime=1600`, 6000 ticks
ends at `BurnTime=400`.

Test-fixture caveats:

- `data merge block` bypasses `AbstractFurnaceBlockEntity#setStack`, which is the only vanilla path
  that computes `CookTimeTotal`. A fixture that does not set `CookTimeTotal:200s` will not smelt.
- `/setblock` with the same block keeps the existing block entity. Clear to air first when resetting
  a furnace, otherwise `RecipesUsed`, `BurnTime`, and inventory persist.
- `tick freeze` stops block-entity ticking and chunk unloading; a chunk stays loaded until unfrozen.
  `/offline` drain still runs on `END_WORLD_TICK` while frozen.
- `loadedChunks` counts differently from the ledger's `active` set around forceloaded chunks; tests
  detect chunk unload through `active` and/or `execute if loaded`.
- Drain work is budgeted to 4096 ticks per world tick, 128 ticks per chunk visit, 64 productive
  visits per call, with a **soft** 2 ms deadline checked between visits. `drainMsWorst` can spike to
  tens/hundreds of milliseconds on a JIT/GC outlier; the hard bound is the tick budget.
- Chunks with no supported block entity settle their `owed` once as forfeited (`unhandledChunks`,
  `forfeitedTicks`), so `paidTicks + fastForwardedTicks == downtime` only over chunks containing
  eligible machines.

For sub-minute tests, `/offline simulate 0.5` is not accepted (integer minutes); use 1 minute
(1200 ticks) or edit `clock.json` / wait. (A test-only fractional argument is intentionally not
exposed.)

## Remaining limitations

- **Stage 2 scope / limitations:** replay covers vanilla hopper automation connected to the
  supported furnace family, brewing stands, and supported passive endpoints (single/trapped/double
  chests, barrels), including components spanning loaded, block-ticking chunks. Multi-chunk
  batches are protected by the durable write-ahead journal; recovery is applied lazily per loaded
  chunk and never force-loads chunks. There is no statistical capture/calculate/apply model, no
  entity/mob/redstone/post-processing/scheduled-tick replay, and no Create or AE2 adapters. (Create
  compatibility is Phase 0 research only — see below; no adapter, runtime dependency, or
  compatibility claim exists.)
- **Fail-closed rejection:** validation is per connected participant cluster, so a single
  unsupported/unreplayable component containing an epoch-eligible tickable rejects every
  participating chunk before any member ticks and forfeits that cluster's remaining owed downtime
  once (`rejectedChunks++`). This includes unsupported tickables/inventory endpoints,
  disabled/powered/loot-table hoppers, loot-table chests/barrels, modded/custom blocks or BEs,
  orphan/mismatched double chests, unavailable/unloaded/not-ready participating chunks, entity
  inventories, item entities in a hopper input area, scheduled block/fluid ticks anywhere in a
  participating chunk, non-epoch component members, connected components backed by an incomplete
  schema-0/1/2 epoch, and participant chunks with no remaining owed ticks or no baselined ledger.
  Components with no epoch-eligible tickable are ignored. A corrupt/incomplete journal file
  disables replay and recovery fail-closed until repaired/removed manually; the file is left
  byte-identical.
- **Hopper/container boundaries:** passive endpoint support is deliberately limited to vanilla
  chests (including trapped/double) and barrels; other vanilla/modded inventories, loot tables,
  entity inventories (e.g. minecarts), and hopper item-entity pickup/input with item entities
  present are rejected. Active/disabled/powered hopper states are not simulated; any such
  configuration rejects the cluster.
- **Quiescence/virtual-time assumptions:** component quiescence requires zero hopper
  cooldowns with no possible insert/extract/hand-off and all machine members individually
  quiescent. A visit batch can still over-pay up to 127 trailing no-op ticks for a component that
  becomes quiescent mid-visit before the next visit detects quiescence. Participating hopper
  `lastTickTime` values are normalized to `liveTime` after replay; differential tests compare
  persisted state with that field intentionally normalized and separately assert the
  normalization.
- Online time while a chunk is unloaded/non-block-ticking does **not** progress it (downtime-only
  model). This is a deliberate behavioural choice; the configurable setting is the maximum credited
  offline duration (`maxOfflineMinutes`).
- Machines are ticked only when the chunk is loaded, block-ticking, and all 8 neighbours are loaded;
  catch-up never loads a chunk. Machines in chunks that never load (e.g. far-away bases) only
  progress while the player visits them / they are force-loaded.
- Epoch identity is `(position, block entity type)`: replacing a supported block entity with a
  **same-type** block entity at the same position during a catch-up window is still
  indistinguishable, and item insertion into an epoch-eligible machine during the window is not
  detected (inherent to the snapshot model; not solved).
- Modded subclasses of `AbstractFurnaceBlockEntity` / `BrewingStandBlockEntity` and custom blocks
  hosting vanilla block entities are rejected until an explicit handler is registered for them.
- Brewing stand replay covers vanilla brewing recipes from the world's `BrewingRecipeRegistry`;
  custom recipes added by other mods to the registry are used by the real ticker, but the stand
  safety gate still requires the exact vanilla block/BE classes. No compatibility with untested
  brewing mods is claimed. Vanilla furnace-family blocks are ticked only with their exact vanilla
  `BlockEntityType`; their vanilla fuel halving (coal = 800 ticks in smoker/blast furnace) comes
  from the real ticker.
- The developer catch-up report defaults to on (`developerLog` / `developerLogDetails`), keeps at
  most 240 pending chat lines when no player is online; per-chunk chat details are capped at 12
  chunks and 8 block-entity events per chunk (server DEBUG logs use the same capped detail lines).
- Quiescence fast-forward assumes no external changes (no players/redstone; connected hopper/
  machine components are evaluated together and never fast-forwarded while any member can still
  interact). A visit batch can over-pay up to 127 trailing no-op ticks for a component that
  becomes quiescent mid-visit.
- A chunk with no epoch-eligible component (or a rejected chunk) forfeits its debt once
  (`unhandledChunks`; rejected chunks also increment `rejectedChunks`). This includes loaded chunks
  that only contain unsupported machines, and it means a machine placed in such a chunk **after**
  downtime was added does not receive that downtime retroactively (by design, epoch-based).
- Singleplayer / single-server first. The same world copied and run on two servers concurrently is
  not locked. `/offline simulate` remains a developer/test command with no permission gate beyond
  vanilla operator level.
- Save performance: ledger changes mark only affected chunks dirty (`setNeedsSaving`), and
  `BEFORE_SAVE`/`SERVER_STOPPING` only dirty currently loaded ledger-dirty chunks. Vanilla
  background-saves dirty chunks (≤20/tick, 10 s per-chunk throttle) on its own; `/save-all flush`
  still forces a full save of all loaded chunks. If a chunk is dirty at shutdown while not loaded,
  the flag is dropped and the chunk relies on the unload save that already wrote it. Stamp-only
  advances (live ticks) are persisted lazily on whatever save happens next, which is safe because
  `offsetSeen`, not `stamp`, drives debt.
- Lifecycle verification boundary: in-client "Save and Quit to Title" (integrated server in the
  client JVM) was not automated; clean shutdown/reopen/restart was verified on a dedicated server,
  and `SERVER_STOPPED` cleanup is audited but not runtime-tested in a headless in-client process.
- Configuration is a single JSON file (`config/offlineprogression.json`) reloaded at world start;
  there is no per-world config override and no in-game config screen (commands only).
- No compatibility layer for third-party mods that read vanilla `LastUpdate`; this mod uses its own
  namespaced keys and leaves vanilla data alone.

## Create compatibility — Phase 0 research (2026-12-18)

**Scope:** Phase 0 only. No Create adapter was implemented, no runtime dependency was added, and no
mod source, build or test file was changed. The existing furnace/brewing-stand behavior and test
results above are unaffected. This section records the Phase 0 verdict and evidence for a possible
Phase 1.

### Verdict

- **GO — conditional, for a Phase 1 feasibility PoC only**, using
  `ledokua/Create-1.21.1-fabric-unofficial` commit
  `a5f02edab422696114aa23132b3a8cd1bbaf717c`.
- **NO-GO** for claiming official Create Fabric support, shipping or redistributing the unofficial
  port JAR/assets, using a stale/outdated port branch, or implementing a generic Create block-entity
  ticker.
- If the gate strictly requires official Create **6.0.10** on Fabric, the verdict is **NO-GO**: no
  such artifact exists.

### Official Create status (Minecraft 1.21.1 / Fabric)

- Modrinth `create` (`LNytGWDc`) lists only `forge` and `neoforge`; `create-fabric` (`Xbc0uyRg`)
  stops at 1.20.1.
- `Fabricators-of-Create/Create`, branch `mc1.21.1/fabric/dev`, is stale at
  `7f1f67b6ecbbde512e8d35404f3621a6875ce838` (2025-03-11, "Create 6.0.2", no releases).
- Official Create `mc1.21.1-6.0.10` tag = `ac0c444d9828da3453ae8cc65338e8de063286fb` (2026-04-20,
  NeoForge-only). The official dev branch HEAD `00685161e16db89abd16457a7fbbae28094186b1`
  (2026-12-13) reports mod version 6.0.11 and NeoForge 21.1.219.

### Candidate evaluated: `ledokua/Create-1.21.1-fabric-unofficial`

- Default branch `master`, HEAD/commit `a5f02edab422696114aa23132b3a8cd1bbaf717c` (2026-11-29,
  "6.0.11-fabric.22: OBJ loader skips faces without a material (roller box)"). The commit is
  unsigned; the repository has no releases, tags or CI workflows.
- **Build:** `gradlew.bat --no-daemon build --console=plain` with JDK 21, Gradle wrapper 9.6.1, Loom
  `1.17-SNAPSHOT` resolved to `1.17.21` -> `BUILD SUCCESSFUL` in 49m 47s.
- **Artifact:** `Create-6.0.11-fabric.22.jar`, 18,796,693 bytes, SHA-256
  `41d0941e82f324427f44fd506a5d42c11703f466d7b4ec1c5ff812e99b296c02`; 13,845 entries (3,281
  classes, 5,340 assets, 4,861 data files), one nested `create-flywheel-server-stub-1.0.6.jar`,
  class major version 65 (Java 21).
- **Gametests:** `gradlew.bat --no-daemon runGameTest --console=plain` -> `BUILD SUCCESSFUL` in
  14m 7s; all 85 required tests passed (85 ran) in 10.81 s on a dedicated server with 47 mods loaded
  and a clean shutdown. The upstream README's claim of 71 gametests is stale; the generated suite
  actually contains 85 valid `@GameTest` methods. `build` does not run `runGameTest`, and `test` is
  `NO-SOURCE`.
- **Runtime metadata:** mod id `create`, version `6.0.11-fabric.22`, Minecraft `1.21.1`, Fabric
  Loader `>=0.19.3`; requires `fabric-api`, `ponder`, `forgeconfigapiport`; recommends `flywheel`;
  the bundled Flywheel stub is mod id `create_flywheel_server`, version `1.0.6`.
- **Critical-class audit:** compared with official 6.0.11 dev, `KineticNetwork`,
  `RotationPropagator`, `SmartBlockEntityTicker`, `MechanicalBearingBlockEntity` and `IBE` are
  identical. `KineticBlockEntity`, `SmartBlockEntity`, `Contraption`, `AbstractContraptionEntity`,
  `ControlledContraptionEntity` and `BeltBlockEntity` differ only by platform/mapping/event-bus
  substitutions. The 6.0.10 -> 6.0.11 critical-class changes are minor (e.g.
  `KineticBlockEntity#validateKinetics` simplification and `SmartBlockEntity#canInteractWithBlock`
  using `player.canInteractWithBlock(pos, 8)`) and remove no replay-breaking side effects.
- **Replay hazards confirmed in source** (must be contained by any Phase 1 adapter): unguarded
  `RotationPropagator#handleRemoved` and `destroyBlock` call sites; `KineticBlockEntity#tick` and
  `setBlock`; `SmartBlockEntity` tick/update paths; `Contraption#addFreshEntity`, `scheduleTick`,
  `setBlock` and `destroyBlock`; `MechanicalBearingBlockEntity#addFreshEntity`.

### Alternative ports checked and rejected

- `sanufsoiii` release `v6.0.10.4-fabric-1.21.1` JAR (`create-fabric-6.0.10.4+1.21.1.jar`, SHA-256
  `30cea15516f9953e9f106475e7ef591d83e55d4bcfbd81db2d7e363ae21eef96`): of 2,510 common class paths
  with UfoPort `0.9.3-d`, 2,284 (91.0%) are byte-identical and 226 differ; critical classes differ
  significantly from official 6.0.10. Assets are stripped and it requires a user-supplied official
  Create JAR via `CreateAssetPackFinder`.
- UfoPort / `mcdos` `0.9.3-d`: older lineage; its nested `create.jar` (SHA-256
  `f7c18343e393d0d07be01e5bfcc4f54744f80c72d28885f1a41efcbdfd936f2f`) matches the `mcdos-windows`
  release and is not aligned with Create 6.0.10.

### Reproducibility and licensing caveats

- Ledokua is unofficial, uses a snapshot Loom version, and has no release/CI pipeline. The pinned
  commit and Loom `1.17.21` must be recorded in any build; the JAR is for local testing only and
  must not be redistributed.
- Upstream Create `LICENSE.md` marks `src/main/resources/assets/**` All Rights Reserved, while
  Ledokua's `LICENSE.txt` is MIT (c) 2026 LeDok and bundles those assets. Its `build.gradle`
  references a missing `LICENSE`, so the built JAR omits a license file. Its own `PORTING_PLAN.md`
  limits copying assets to local/personal testing.
- Non-fatal build warnings: 181 duplicate-input-class warnings, a Mercury source-remap error for
  `KeyMappingExtension`, and 10 deprecation/removal warnings. Gametest startup logs include non-fatal
  data-fixer and missing `server.properties` warnings.

### Phase 1 conditions (if approved)

- Pin commit `a5f02eda...`, the built JAR SHA-256 above, and Loom `1.17.21`; keep the artifact
  local-test-only and do not redistribute the JAR or assets.
- Implement a dedicated Create adapter/reconciliation layer with explicit side-effect containment
  and an explicit chunk-loading policy; a generic Create block-entity ticker is not acceptable.
- Re-baseline if official Create Fabric support appears or the gate hard-requires exact 6.0.10.
- Until then, this mod has **no Create compatibility**: only vanilla furnace-family and brewing
  stand replay are supported.
