# Offline Progression for Minecraft — Research Dossier

**Status:** research dossier + implemented furnace replay PoC (2026-12-15).
**Target:** Minecraft **1.21.1**, **Fabric**, **Yarn** names, singleplayer-first.
**Written:** 2026-12-14.
**Author:** research session (OpenCode Plan mode).

> Evidence tags used throughout:
> **[V]** = verified in bytecode / mappings / real mod source during this session.
> **[H]** = hedged: strong indication, one detail not directly confirmed.
> **[U]** = unverified / explicitly open.

---

## 0. Table of contents

1. Verdict (TL;DR)
2. How the evidence was produced (reproducible)
3. Minecraft 1.21.1 internals — what ticks, when, and why it matters
4. Prior art — five mods, eleven questions
5. Deep dive: Offline Progression (CurseForge) = `Romoslayer/Elapsed`
6. Deep dive: Anabiosis, Missed Time, The Block Keeps Ticking, TimeTick
7. Mod compatibility (Create, AE2, Mekanism) with source evidence
8. Proposed architecture
9. Production engine vs full-simulation engine
10. Time, data safety, idempotency rules
11. Performance model and feasibility arithmetic
12. Risks with severity
13. Roadmap
14. Smallest PoC that de-risks everything
15. Open questions / verification backlog
16. References
17. Appendix A — Yarn ↔ Mojang name table
18. Appendix B — 1.21.1 API traps that will bite a port
19. Implementation addendum (2026-12-15)
20. Time-model hardening: downtime-only ledger, epochs, quiescence (2026-12-16)

---

## 1. Verdict (TL;DR)

**Feasible, but only as a "reconciler", not as a simulator.**

Three load-bearing facts:

1. **Vanilla does not tick an empty world, and in 1.21.1 it does not even random-tick chunks that are far from a player.**
   In `ServerChunkManager#tickChunks`, the call to `ServerWorld#tickChunk` is nested under a condition that includes
   `ChunkMap#shouldTick(ChunkPos)` — whose **official Mojang name is `anyPlayerCloseEnoughForSpawning`**: it returns true
   only if some non-spectator player is within 128 blocks (squared distance < 16384). Zero players ⇒ zero random ticks,
   zero ice/snow, zero `increaseInhabitedTime`. **[V]**
2. **`gameTime` is not a clock for absence.** `ServerWorld#tickTime()` is called only when `TickManager#shouldTick()` is
   true, and the server simply does not run while the world is closed. Singleplayer additionally pauses the integrated
   server when the pause menu is open (`MinecraftServer#isPaused()`). Any design based on `getGameTime() - stamp` needs a
   wall-clock correction. **[V]**
3. **The proven architecture is timestamp-per-chunk stored atomically inside the chunk's own NBT, with bounded
   per-tick catch-up work.** That is what the only actively maintained mod in this niche does ("Offline
   Progression"/Elapsed), and it is the only design that is correct across crashes and rollbacks. **[V]**

**Recommendation:** hybrid reconciler with three engines:
statistical handlers (default), bounded **real-tick replay** (for modded machines/Create/hoppers), and an
online-rate-measurement fallback for farms nobody modelled.
**Do not build a custom redstone/physics/kinetics engine** — no evidence justifies it and all five prior-art mods refuse
that problem.

**Biggest risk is not performance. It is false precision** — and the second is runaway chunk loading during catch-up.

---

## 2. How the evidence was produced (reproducible)

This matters because the claims in §3 are bytecode-level, not wiki-level.

### 2.1 Mappings

- Yarn **1.21.1+build.3**, `mergedv2` tiny v2:
  `https://maven.fabricmc.net/net/fabricmc/yarn/1.21.1+build.3/yarn-1.21.1+build.3-mergedv2.jar`
  → extracted to `%TEMP%\mcr\yarn\mappings\mappings.tiny`
- Official Mojang server mappings for 1.21.1 (used to resolve Yarn↔Mojang name drift):
  `https://piston-data.mojang.com/v1/objects/03f8985492bda0afc0898465341eb0acef35f570/server.txt`

Tiny v2 layout used here:
- class line: `c <official> <intermediary> <named>`
- member line: `\t<m|f> <desc> <official> <intermediary> <named>`

### 2.2 Decompilation

- Vanilla 1.21.1 `server.jar`, inner `META-INF/versions/1.21.1/server-1.21.1.jar`
- Vineflower 1.10.1 (`-dgs=1 -rsy=1`)
- Decompiled classes of interest landed in `%TEMP%\mcr\mc\src`, `src2`, `src3`:
  `aqu`(ServerWorld), `aqs`(ServerChunkManager), `aqb`(ServerChunkLoadingManager), `dcw`(World),
  `dvi`(WorldChunk), `dvj`(ChunkSection), `ddh`(SpawnHelper), `ddg`(SpawnDensityCapper),
  `eyq`(WorldTickScheduler), `brc`(TickManager), `all`(ServerTickManager),
  `dxr`(ServerEntityManager), `dxt`(entity chunk load status enum), `dqh`(BlockEntity), `dsa`(BlockEntityTickInvoker),
  `MinecraftServer.java`.

### 2.3 Mod sources read

| Mod | Repo | Branch |
|---|---|---|
| Offline Progression / Elapsed | `Romoslayer/Elapsed` | `main` (zip snapshot) |
| Anabiosis | `1Aa1k/anabiosis` | default |
| Missed Time | `Buuz135/Missed-Time` | `main` |
| The Block Keeps Ticking | `MagicJinn/The-Block-Keeps-Ticking` | default |
| TimeTick | `Luzyvert/timetick` | `26.3` (+ `1.20.1`, `1.21.11`) |
| Create | `Creators-of-Create/Create` | `mc1.21.1/dev` |
| AE2 | `AppliedEnergistics/Applied-Energistics-2` | `1.21.1` |
| Mekanism | `mekanism/Mekanism` | `1.21.x` |
| Fabric API | `FabricMC/fabric` | `1.21.1` |

### 2.4 Tooling constraints hit

- `websearch` tool unavailable (HTTP 402). Used direct HTTP + GitHub API + `raw.githubusercontent.com`.
- No git CLI; used `codeload.github.com/<repo>/zip/...`.
- `minecraft.wiki` is behind a Cloudflare JS challenge → not usable as a source here. Vanilla claims are therefore
  taken from bytecode, which is stronger anyway.
- Vineflower fails on `SpawnHelper#spawn` (decompiler NPE) — that one method's internals are **[U]**.

---

## 3. Minecraft 1.21.1 internals — what ticks, when, and why it matters

All names below are Yarn 1.21.1. Claims tagged **[V]** were read off decompiled 1.21.1 bytecode.

### 3.1 Server tick chain

```
MinecraftServer#tick(BooleanSupplier)           // official: tick
 └─ MinecraftServer#tickWorlds(BooleanSupplier) // official: tickWorlds
     └─ for each ServerWorld: ServerWorld#tick(BooleanSupplier)
```

- Autosave: `MinecraftServer#tick` calls `saveAll` every `getAutosaveInterval()` ticks (≈6000 default, i.e. 5 min). **[V]**
- `MinecraftServer#isPaused()` exists and is consulted by the run loop. Integrated server pauses on menu;
  `pause-when-empty-seconds` pauses an empty dedicated server. **[V/H]** (method verified; property name is vanilla
  `server.properties` behaviour, not re-verified here)
- `/tick freeze` is separate: it sets `TickManager#isFrozen`; the server keeps running but world logic is skipped. **[V]**

### 3.2 `ServerWorld#tick` — order reconstructed from bytecode **[V]**

```java
public void tick(BooleanSupplier shouldKeepTicking) {
    Profiler p = getProfiler();
    isInBlockTick = true;
    TickManager tm = getTickManager();          // World#getTickManager
    boolean live = tm.shouldTick();             // TickManager#shouldTick

    if (live) { getWorldBorder().tick(); tickWeather(); }

    int sleepPct = getGameRules().getInt(GameRules.PLAYERS_SLEEPING_PERCENTAGE);
    if (sleepManager.canSkipNight(sleepPct) && sleepManager.canResetTime(sleepPct, players)) {
        if (getGameRules().getBoolean(GameRules.DO_DAYLIGHT_CYCLE)) {
            long t = properties.getTimeOfDay() + 24000L;
            setTimeOfDay(t - t % 24000L);
        }
        wakeSleepingPlayers();
        if (getGameRules().getBoolean(GameRules.DO_WEATHER_CYCLE) && isRaining()) resetWeather();
    }

    calculateAmbientDarkness();                 // World#calculateAmbientDarkness
    if (live) tickTime();                       // <-- gameTime advances ONLY here

    if (!isDebugWorld() && live) {
        getBlockTickScheduler().tick(getTime(), 65536, this::tickBlock);   // WorldTickScheduler#tick
        getFluidTickScheduler().tick(getTime(), 65536, this::tickFluid);
    }

    if (live) raidManager.tick();

    getChunkManager().tick(shouldKeepTicking, true);   // ServerChunkManager#tick -> tickChunks

    if (live) processSyncedBlockEvents();

    isInBlockTick = false;

    boolean active = !players.isEmpty() || !forcedChunks.isEmpty();
    if (active || idleTicks++ < 300) {
        entityManager.forEach(entity -> { /* see 3.5 */ });
        tickBlockEntities();                    // World#tickBlockEntities
    }
    entityManager.tick();                       // ServerEntityManager bookkeeping
}
```

**Design consequences**

- `tickTime()` (and therefore `gameTime`) is inside `if (live)`. Freezing or stopping the server stops the clock.
- **Entities *and block entities* stop entirely after 300 ticks with no players and no forced chunks.** Loading a chunk
  is not enough to make it tick; you must also satisfy this condition or call the tickers yourself.
- Scheduled ticks are capped at **65536 per world per tick** (§3.6).

### 3.3 Which chunks tick — `ServerChunkManager#tickChunks` **[V]**

Reconstructed:

```java
private void tickChunks() {
    long now = world.getTime();
    long delta = now - lastTickTime;
    lastTickTime = now;
    if (world.isDebugWorld()) return;

    List<ChunkWithHolder> chunks = allLoadedChunksWithNonNullWorldChunk();
    if (!world.getTickManager().shouldTick()) return;           // <-- master gate

    int spawnableChunks = chunkTicketManager.getSpawningChunkCount();
    SpawnHelper.Info info = SpawnHelper.setupSpawn(spawnableChunks, world.getEntities(), this::getChunk, new SpawnDensityCapper(chunkMap));
    boolean doSpawning  = gameRules.getBoolean(GameRules.DO_MOB_SPAWNING);
    Util.shuffle(chunks, world.random);
    int randomTickSpeed = gameRules.getInt(GameRules.RANDOM_TICK_SPEED);   // GameRules.RANDOM_TICK_SPEED
    boolean every400    = world.getServer().getTicks() % 400L == 0L;

    for (ChunkWithHolder c : chunks) {
        WorldChunk chunk = c.chunk;
        ChunkPos pos = chunk.getPos();

        if (world.shouldTick(pos) && chunkMap.shouldTick(pos)) {
            chunk.increaseInhabitedTime(delta);

            if (doSpawning && (spawnAnimals || spawnMonsters) && world.getWorldBorder().contains(pos)) {
                SpawnHelper.spawn(world, chunk, info, spawnAnimals, spawnMonsters, every400);
            }

            if (world.shouldTickBlocksAt(pos.toLong())) {
                world.tickChunk(chunk, randomTickSpeed);
            }
        }
    }
    if (doSpawning) world.tickSpawners(spawnAnimals, spawnMonsters);
}
```

The three gates, resolved:

| Gate | Real meaning |
|---|---|
| `world.shouldTick(pos)` | `ServerEntityManager#shouldTick` → chunk's entity section load status == *ticking* (official `ServerLevel#isPositionTickingWithEntitiesLoaded`) |
| `chunkMap.shouldTick(pos)` | **Official name: `anyPlayerCloseEnoughForSpawning`** — `!player.isSpectator() && squaredDistance < 16384` (128 blocks) |
| `world.shouldTickBlocksAt(pos)` | `ChunkTicketManager#shouldTickBlocks(long)` — ticket level ≤ block-ticking (this is what `ChunkTicketType.FORCED` satisfies) |

**This is the single most important finding of the whole research:** vanilla's own "should this chunk tick" predicate for
random ticks is player-centric. An offline mod must **bypass** this predicate, not extend it.

Additional detail: when `TickManager.shouldTick()` is false, *nothing* in `tickChunks` runs — no spawning, no inhabited
time, no random ticks. `TickManager#shouldTick()` is the correct "is the game actually live" check for any framework code.

### 3.4 `ServerWorld#tickChunk(WorldChunk, int randomTickSpeed)` **[V]**

```java
void tickChunk(WorldChunk chunk, int randomTickSpeed) {
    // thunder/lightning: 1/100000 per tick (with rain/thunder checks)
    for (int i = 0; i < randomTickSpeed; i++)
        if (random.nextInt(48) == 0) tickIceAndSnow(randomPosInChunk());

    if (randomTickSpeed > 0) {
        for (ChunkSection section : chunk.getSectionArray()) {
            if (!section.hasRandomTicks()) continue;              // palette gate
            int bottomY = chunk.sectionIndexToCoord(i);
            for (int n = 0; n < randomTickSpeed; n++) {
                BlockPos p = randomPosInChunk(x, bottomY, z, 15);
                BlockState s = section.getBlockState(localX, localY, localZ);
                if (s.hasRandomTicks()) s.randomTick(this, p, random);
                FluidState f = s.getFluidState();
                if (f.hasRandomTicks()) f.randomTick(this, p, random);
            }
        }
    }
}
```

- `ChunkSection#hasRandomTicks()` is a **palette** check, not a scan → this is the cheap gate all prior-art mods reuse
  (`maybeHas` in BKT/Elapsed).
- Growth is a **Poisson process**: per tick, per eligible block, `randomTickSpeed` Bernoulli trials out of 4096
  positions. Therefore over `N` ticks the number of `randomTick` calls for one block is
  `Binomial(N * randomTickSpeed, 1/4096)`, well approximated by `Poisson(N * randomTickSpeed / 4096)`.
  **Correct offline sampling = draw from that Poisson, not `round(N*rate)`.**

### 3.5 Entities, block entities, spawning

**Entities**
- `ServerWorld#tickEntity`, `ServerWorld#tickPassenger`.
- Per-entity in `ServerWorld#tick`: skip if removed; `TickManager#shouldSkipTick(entity)`; then `checkDespawn`; then only
  tick if the entity's chunk is ticking (`ChunkTicketManager#shouldTickEntities`). **[V]**
- The whole entity loop is additionally skipped when `players.isEmpty() && forcedChunks.isEmpty()` for > 300 ticks. **[V]**

**Block entities**
- `World#tickBlockEntities()`:
  ```java
  push("blockEntities");
  merge pendingBlockEntityTickers into blockEntityTickers;
  boolean live = getTickManager().shouldTick();
  for (Iterator<BlockEntityTickInvoker> it = blockEntityTickers.iterator(); it.hasNext(); ) {
      BlockEntityTickInvoker inv = it.next();
      if (inv.isRemoved()) it.remove();
      else if (live && shouldTickBlockPos(inv.getPos())) inv.tick();
  }
  ```
  **[V]** (the `live` gate is `this.s().i()` = `getTickManager().shouldTick()`; the position gate is
  `World#shouldTickBlockPos`)
- Tickers are registered through `World#addBlockEntityTicker(BlockEntityTickInvoker)` and are created from
  `BlockEntityProvider#getTicker(World, BlockState, BlockEntityType)` → `BlockEntityTicker#tick(World, BlockPos, BlockState, BlockEntity)`.
  **[V]**
- **This is the replay API.** There is no generic `BlockEntity#tick()` in 1.21.1; you must ask the *block* for its ticker.
- Because the ticker list is drained by `isRemoved()`, in practice it only holds entries for loaded chunks. **[H]**

**Spawning**
- `SpawnHelper#setupSpawn(int spawnableChunkCount, Iterable<Entity> entities, SpawnHelper.ChunkSource, SpawnDensityCapper)`
  builds `SpawnHelper$Info`: per-`SpawnGroup` counts vs `SpawnGroup#getCapacity()`, scaled by spawnable chunks. **[V]**
- `SpawnHelper#spawn(ServerWorld, WorldChunk, SpawnHelper.Info, boolean animals, boolean monsters, boolean every400Ticks)` **[V]**
- `SpawnDensityCapper#canSpawn(SpawnGroup, ChunkPos)` bounds local density. **[V]**
- `SpawnHelper.MIN_SPAWN_DISTANCE = 24`, `MAX = 128`, `CHUNK_AREA = 17²`. **[V]**
- The exact inner spawn loop is **[U]** — Vineflower cannot decompile `SpawnHelper#spawn`.

### 3.6 Scheduled ticks / redstone **[V]**

- `WorldTickScheduler#tick(long time, int maxTicks, BiConsumer<BlockPos, T> action)`:
  1. collect draining containers whose chunk passes the `LongPredicate` given at construction,
  2. run up to `maxTicks` due ticks,
  3. cleanup.
- In `ServerWorld`, **both** the block scheduler (`S`) and the fluid scheduler (`T`) are constructed with
  `this::d` = `isPositionTickingWithEntitiesLoaded(long)`. **[V]**
- So scheduled ticks (repeaters, pistons, observers, torches, fluid flow, leaf decay) are gated on entity-ticking status,
  not merely "loaded".
- The queue state is persisted per chunk. **This is why redstone cannot be modelled statistically**: it is discrete
  event ordering, not a rate.

### 3.7 Loot tables **[V]**

- `LootTable#generateLoot(LootContextParameterSet params, long seed, Consumer<ItemStack> consumer)`
- `LootTable#generateLoot(LootContextParameterSet params, Consumer<ItemStack>)`
- `LootContextParameterSet.Builder`, `LootContextTypes`
- Expected-value computation is possible for simple pools (weights × counts), but functions (enchantments, smelting,
  explosion decay, `set_count` with uniform ranges) make it a *partial* model with a stated error band.

### 3.8 Persistence **[V]**

- `net.minecraft.world.PersistentState` (`save`, `writeNbt`, `markDirty`, `isDirty`)
- `net.minecraft.world.PersistentStateManager#getOrCreate(Type, Supplier, String)`, `#get`, `#set`, `#save`
- `ServerWorld#getPersistentStateManager`
- Fabric alternative: `AttachmentRegistry.createPersistent(Identifier, Codec)` — but see §10.2 for why attachments are the
  **wrong** place for the timestamp.

### 3.9 Fabric API events on 1.21.1 **[V]**

| Need | 1.21.1 name |
|---|---|
| chunk level-type change | `ServerChunkEvents.CHUNK_LEVEL_TYPE_CHANGE` (callback: `ChunkLevelType old, ChunkLevelType new`) |
| chunk load / unload | `ServerChunkEvents.CHUNK_LOAD`, `ServerChunkEvents.CHUNK_UNLOAD` |
| entity load | `ServerEntityEvents.ENTITY_LOAD` |
| tick hooks | `ServerTickEvents.START_SERVER_TICK`, `END_SERVER_TICK`, `START_WORLD_TICK`, `END_WORLD_TICK` |
| lifecycle | `SERVER_STARTED`, `SERVER_STOPPING`, `SERVER_STOPPED`, `BEFORE_SAVE`, `AFTER_SAVE` |
| persistence | vanilla `PersistentStateManager`, or `AttachmentRegistry` |

**Trap:** `ServerChunkEvents.FULL_CHUNK_STATUS_CHANGE` does **not exist** on 1.21.1. That name appears in 1.21.2+/26.x and
is what Anabiosis and The Block Keeps Ticking use. On 1.21.1 you must use `CHUNK_LEVEL_TYPE_CHANGE` with `ChunkLevelType`.

---

## 4. Prior art — five mods, eleven questions

### 4.1 Comparison matrix

Legend: "—" = not implemented / not applicable.

| Question | **Anabiosis** | **Missed Time** | **Offline Progression (Elapsed)** | **The Block Keeps Ticking** | **TimeTick** |
|---|---|---|---|---|---|
| 1. Elapsed time recording | Fabric persistent chunk attachment `last_live_time`; stamped on chunk load/unload; elapsed = `gameTime - stamp` | `SavedData` `lastPlayedEpochMillis`, every 20 ticks; offline minutes × ticks-per-minute → budget | `ElapsedClock`: `gameTime + offsetTicks`; downtime added at startup minus recovered gameTime; `elapsed.json` | chunk attachment `last_realtime_update_ms` (real-time mode) or world time | Cardinal Components chunk `tickTime` |
| 2. Chunk selection | `CHUNK_LOAD` + attachment; optional "sim regions" | **none** — ticks what is loaded around the player | queue on chunk load; requires `shouldTickBlocksAt` **and** all 8 neighbours loaded | `FULL_CHUNK_STATUS_CHANGE` into/out of `BLOCK_TICKING` | `BLOCK_TICKING`; block list captured at unload |
| 3. Replay vs math | both (Poisson random ticks + arithmetic furnace/brewing + opt-in real-tick sim regions) | **replay** (`level.tick(() -> true)` N times) | **math** (capture → calculate → apply) | **math** (per-block arithmetic `TickingCalculator`) | **math** (`ticks × randomTickSpeed/4096` samples) |
| 4. Block entities | furnace/brewing arithmetic incl. `RecipesUsed` XP | yes (real tick) | furnace, smoker, blast furnace, brewing stand, campfire (real classes; subclass opt-in) | registered `TickingObject` + mixins | no |
| 5. Scheduled ticks | **excluded** | yes (real tick) | **never** | no | no |
| 6. Redstone | no | incidentally yes (real tick, loaded area only) | **never** (documented) | no | no |
| 7. Mob spawning | only in sim regions (`NaturalSpawner.spawnForChunk`) | yes (real tick; needs player for 128-block gate) | **never** (only baby growth, breeding cooldown, chicken eggs) | no | no |
| 8. Hoppers | only in sim regions (`HopperBlockEntity.pushItemsTick`) | yes (real tick) | **never** | no | no |
| 9. Modded machines | no | partially, via real ticks | no (vanilla classes only) | no | no |
| 10. Performance | per-tick ms budget for sim regions; palette gating | speed multiplier + ramp + pause; cost O(missed ticks × world tick) | 8 chunks/tick, 2048 ops/tick, 64 entities/tick, scan = 16 ops/section, dimension rotation, caps | palette `maybeHas`, resumable `ScanCursor` ≤20 ticks, inhabited-time gate, "lazy tax" | throttled queue, 35 ms/tick |
| 11. Limits | gameTime freezes when server empty; no redstone; sim regions expensive & opt-in | singleplayer only; **doesn't force-load**, only loaded area advances; cost linear in absence | explicit non-goals list; approximations for light/copper/saplings | no redstone/scheduled ticks; per-block only; mixin per block | random ticks only; snapshot at unload |

### 4.2 What the matrix implies

- **2/5 use real replay** (Missed Time; Anabiosis's sim regions). Both pay O(missed ticks) and both are fragile for long
  absences. Missed Time's approach is the best *PoC*, not a production design.
- **3/5 use per-chunk timestamps + math** and all three independently settled on "chunk becomes block-ticking" as the
  trigger. That is strong convergent evidence for §8.5.
- **Only one (Elapsed) treats crash-safety/idempotency as a first-class problem**, and its trick (§5) is the most
  important single idea in the niche.
- **None supports modded machines.** That is the actual gap.

### 4.3 Legal note

Elapsed is **PolyForm Shield 1.0.0** — permits use/modification/redistribution but forbids offering something that
competes with it. Study it; do not copy code or assets. Independent implementation from vanilla evidence is the safe path.

---

## 5. Deep dive: Offline Progression (CurseForge) = `Romoslayer/Elapsed`

The CurseForge mod literally named **"Offline Progression"** is backed by `Romoslayer/Elapsed`
(`https://www.curseforge.com/minecraft/mc-mods/elapsed`). Repo pushed 2026-12-13. Licence: PolyForm Shield 1.0.0.
Loaders: Fabric, Forge, NeoForge. Versions: 1.20.1, 1.21.1, 26.2, 26.3, 26.4.

### 5.1 Stated design

> "Elapsed does **not** keep chunks loaded and does **not** simulate them: when a chunk (or an animal) loads again, it
> works out once how much time passed and what the supported things in it would have done in that time, and applies the
> result."
>
> "Reconcile elapsed time. Do not simulate absence."

Supported: furnaces/smoker/blast furnace, brewing stand, campfires, wheat/carrots/potatoes/beetroot/torchflower,
melon/pumpkin stems, nether wart/cocoa/sweet berries, sugar cane/cactus/bamboo, kelp/weeping/twisting/cave vines,
saplings (2nd stage only), copper oxidation, baby animals, breeding cooldown, chicken eggs (capped, default 2).

Never: redstone, hoppers, fluids, mob movement/AI/combat, villagers, tree generation, leaf decay, chunk loading.

### 5.2 The timestamp trick (the key idea) — `Common/src/mc21/.../mixin/ChunkSerializerMixin.java`

```java
@Mixin(ChunkSerializer.class)
public abstract class ChunkSerializerMixin {
    private static final String LAST_UPDATE = "LastUpdate";

    @Inject(method = "write", at = @At("RETURN"))
    private static void elapsed$stampChunk(ServerLevel level, ChunkAccess chunk, CallbackInfoReturnable<CompoundTag> cir) {
        CompoundTag tag = cir.getReturnValue();
        tag.putLong(LAST_UPDATE, Timestamps.chunkStamp(level, chunk, tag.getLong(LAST_UPDATE)));
    }

    @Inject(method = "read", at = @At("RETURN"))
    private static void elapsed$readStamp(... CallbackInfoReturnable<ProtoChunk> cir) {
        Timestamps.readChunkStamp(level, cir.getReturnValue(), tag.getLong(LAST_UPDATE));
    }
}
```

`Timestamps.chunkStamp` writes `clock.now() - debt`; `readChunkStamp` unwraps `ImposterProtoChunk` and sets debt.
Why this is correct: **the stamp and the world state are written in the same NBT compound**, so they can never disagree,
not after a crash and not after restoring a backup. Entities use a normal NBT key `elapsed:saved_at`.

### 5.3 Clock — `Common/src/main/java/dev/romoslayer/elapsed/time/ElapsedClock.java`

```java
now() = overworld.getGameTime() + state.offsetTicks;

// constructor, when re-opening an existing world:
if (!fresh && enabled && useRealTime && lastRealTimeMillis > 0) {
    long recovered = lastGameTime == UNSET ? 0 : gameTime - lastGameTime;
    downtimeAddedAtStart = downtimeTicks(System.currentTimeMillis() - lastRealTimeMillis,
                                         recovered, config.globalCapTicks());
    offsetTicks += downtimeAddedAtStart;
}

static long downtimeTicks(long realMillisSinceSave, long recoveredGameTicks, long capTicks) {
    long realTicks = Math.max(0L, realMillisSinceSave) / 50L;
    return Math.min(Math.max(0L, realTicks - Math.max(0L, recoveredGameTicks)), Math.max(0L, capTicks));
}

// while disabled, the clock must stand still:
if (!enabled && lastGameTime != UNSET && gameTime > lastGameTime)
    offsetTicks -= gameTime - lastGameTime;
```

- `elapsedSince(savedAt)`: `<= 0` → 0; future stamps → 0; clamp to global cap; optional `countTimeBeforeInstall`.
- Atomic write: temp file + `Files.move(..., ATOMIC_MOVE)`; unreadable file ⇒ new clock, catch up nothing (fail closed).
- Save cadence: every `CLOCK_SAVE_INTERVAL = 6000` ticks **and** on shutdown.

### 5.4 Catch-up — `Common/src/main/java/dev/romoslayer/elapsed/core/CatchupManager.java`

Defaults (from `ElapsedConfig`): **`chunksPerTick = 8`, `maxOperationsPerTick = 2048`, `entitiesPerTick = 64`**,
`maxCatchupHours = 24` global, per-system caps 12–24 h, `maxEggsPerCatchup = 2`.

Per tick:

```java
if (++ticksSinceClockSave >= 6000) clock.save();
clock.tick(enabled);                       // stands still while disabled
if (!enabled) { prune(); return; }

for (level : rotated(chunkQueues.keySet(), rotation++)) {         // fairness
    checks = min(queue.size(), chunksPerTick * 8);                // CHECKS_PER_SLOT = 8
    for (i < checks && chunks < chunksPerTick && ops < maxOperationsPerTick) {
        pending = queue.poll();
        if (debt <= 0 || chunk no longer loaded) continue;
        if (!dimensionActive) { debt = 0; continue; }
        if (!level.shouldTickBlocksAt(pack(pos)) || !neighboursLoaded(level, pos)) {
            queue.add(pending);      // not ready; keep the debt
            continue;
        }
        ops += catchUpChunk(level, chunk);   // whole chunk in one go
        chunks++;
    }
}
// entities have a separate budget so chunks cannot starve them
```

`catchUpChunk`:
- iterate `chunk.getBlockEntities().values()`, skip removed, look up handler;
- scan sections only if `!section.hasOnlyAir() && section.maybeHas(registry::mayHandle)`; a scanned section costs 16 ops;
- collect candidate positions **first**, then run handlers (so a plant grown by another handler is not processed twice);
- `debt = 0`; if anything changed, `markUnsaved(chunk)` so the next save writes a fresh stamp;
- `SECTION_SCAN_COST = 16`, block-entity visit = 1 op, handler = declared cost.

Readiness gate = `shouldTickBlocksAt(pack(pos))` **and** all 8 neighbours loaded — explicitly "so nothing caught up here
can make the game load a chunk".

Entities: separate queue, `isPositionEntityTicking(entity.blockPosition())` gate; all handlers `capture` before any
`apply` ("a chick's egg timer depends on its age").

Failure isolation: `registry.isFailed(id)`; a handler that throws `RuntimeException|LinkageError` is disabled for the
session (`/elapsed reload` re-enables). Block-handler results are memoised by state (`forState` cache).

Metrics: `Burst(ticks, chunks, entities, operations, nanos, worstTickNanos, worstTickOperations, longestWaitTicks)`,
`worstTickNanos`, `longestWaitTicks`, queue sizes — all surfaced via `/elapsed status`.

### 5.5 Growth model (statistical) — `README.md`

> "Random ticks reach a block as a Poisson process, so a plant's growth steps over a stretch of time are a Poisson
> process too, with the vanilla per-tick growth chance. Elapsed draws the outcome directly — a handful of random numbers
> per plant — instead of replaying ticks. Furnaces and brewing stands follow their real tick logic on a copy of their
> contents but skip the stretches where only a timer counts."

Documented approximations: current world (light, neighbours, `random_tick_speed`) assumed for the whole absence; copper
neighbour ordering; sapling sky-light assumed 50%; things placed between "chunk starts ticking" and "catch-up runs" share
in the catch-up; NeoForge/Forge brewing events are not fired for caught-up brews.

### 5.6 Version split (portable pattern)

`Common/src/main/java` (shared) + `Common/src/mc20`, `mc21`, `mc26` (generation differences) +
`Common/src/version/<mc>` (per-drop differences) + one loader module per platform.
`Versioned.markUnsaved`, `Versioned.chunkX/Z`, `Versioned.packChunk`, `Versioned.dimensionId` are the seams.

---

## 6. Deep dive: the other four

### 6.1 Anabiosis (`1Aa1k/anabiosis`, Fabric, MC 26.x, MIT)

- `CatchupEngine`, `ReplayEngine`, `BlockEntityCatchup`, `FarmRateRecorder`, `SimRegionManager`, `AnabiosisConfig`, 7 mixins.
- Trigger: `ServerChunkEvents.CHUNK_LOAD` + Fabric persistent chunk attachment `last_live_time`, stamped on load and unload.
  Elapsed = `level.getGameTime() - stamp`. **README warns that game time freezes when the server is empty
  (`pause-when-empty-seconds`)** — i.e. the author knows the clock is wrong for true absence.
- Three engines:
  1. Poisson-sampled missed random ticks calling `state.randomTick` per eligible block;
  2. arithmetic furnace/brewing catch-up, preserving `RecipesUsed` XP;
  3. opt-in **sim regions** that fast-forward real ticks: `NaturalSpawner.spawnForChunk`,
     `level.tickNonPassenger(entity)`, `HopperBlockEntity.pushItemsTick`, `SpawnerBlockEntity.serverTick`, under a
     per-tick millisecond budget.
- Excludes scheduled ticks and redstone by design.
- Also has `FarmRateRecorder` — the only prior-art instance of online rate measurement (see §8.4 engine 3).

### 6.2 Missed Time (`Buuz135/Missed-Time`)

- Singleplayer-only in practice; `RecoveryManager`, `MissedTimeSavedData`, `ServerLevelMixin`, `RecoveryParticipant`.
- `lastPlayedEpochMillis` in `SavedData`, persisted every 20 ticks. On join: offline minutes × config
  "ticks per minute" ⇒ tick budget; then repeatedly `level.tick(() -> true)` for all levels, wrapping Fabric
  `START/END_SERVER_TICK` and `START/END_WORLD_TICK`, with speed multiplier, ramp-up and pause.
- **Does not force-load chunks**, so only the area loaded around the player advances.
- `ServerLevelMixin` cancels `tick` when paused.
- Value: proof that real replay works and is simple; cost is O(missed ticks). For 24 h that is 1,728,000 world ticks.

### 6.3 The Block Keeps Ticking (`MagicJinn/The-Block-Keeps-Ticking`)

- `WorldSimulator`, `ChunkSimScheduler`, `Timer`, `TickingCalculator`, `TickingObject`, `CommonClass`,
  `FabricPlatformHelper`, `CropBlockMixin`.
- Trigger: `FULL_CHUNK_STATUS_CHANGE` on transitions into/out of `BLOCK_TICKING`.
- Two time modes: world time (`gameTime`) or real time (`System.currentTimeMillis()/50` stored in a chunk attachment
  `last_realtime_update_ms`).
- Registry of `TickingObject`s; per-block arithmetic in `TickingCalculator`
  (e.g. `chancePerTick = 1/((25/growthSpeed)+1)`).
- Perf: palette `maybeHas` per section, resumable `ScanCursor` spread over ≤20 ticks, inhabited-time gate, "lazy tax".
- No redstone, no scheduled ticks.

### 6.4 TimeTick (`Luzyvert/timetick`, Fabric, Cardinal Components)

- Chunk component `tickTime` + a list of block positions captured by a full chunk scan **at unload**.
- On `BLOCK_TICKING`: `ticksPassed * (randomTickSpeed / 4096)` samples, each invoking `state.randomTick` from a throttled
  task queue (35 ms/tick).
- Snapshot-at-unload means blocks placed after the scan are missed; blocks broken before catch-up are re-checked at apply.

---

## 7. Mod compatibility (source-verified)

### 7.1 Create (`mc1.21.1/dev`) — replay only

```java
// foundation/blockEntity/SmartBlockEntity.java
public void tick() {
    if (!initialized && hasLevel()) { initialize(); initialized = true; }
    if (lazyTickCounter-- <= 0) { lazyTickCounter = lazyTickRate; lazyTick(); }
    forEachBehaviour(BlockEntityBehaviour::tick);
}
public void onChunkUnloaded() { super.onChunkUnloaded(); chunkUnloaded = true; }
public boolean isVirtual() { return virtualMode; }
```

```java
// content/kinetics/base/KineticBlockEntity.java
public void tick() { /* rotation/stress propagation via the kinetic network */ }
```

- `initialize()` runs lazily on the **first tick** (or first NBT read, via `BlockEntityBehaviourEvent`). A machine that
  never ticks is *uninitialized*, so a statistical handler cannot reliably read its behaviours.
- `KineticBlockEntity#tick` does the network/stress fixpoint.
- Contraptions are **entities** (`Contraption#tickStorage` from the contraption entity), so they are in the entity loop,
  not the block-entity loop.
- **Policy:** replay-only, and only when the whole kinetic network's chunks are loaded; otherwise you get rotation with
  no consumers and stress desync.

### 7.2 Applied Energistics 2 (`1.21.1`) — not reachable via block-entity replay

```java
// appeng/hooks/ticking/TickHandler.java
private void onServerLevelTickStart(LevelTickEvent.Pre e) { ... g.onLevelStartTick(level); ... }
private void onServerLevelTickEnd(LevelTickEvent.Post e)   { ... g.onLevelEndTick(level); ... }
private void onServerTickStart(ServerTickEvent.Pre e)      { ... g.onServerStartTick(); ... }
private void onServerTickEnd(ServerTickEvent.Post e)       { ... g.onServerEndTick(); ... }
```

```java
// appeng/me/Grid.java
public void onServerStartTick() { ... }
```

- Grids are driven by **level/server tick hooks**, not block-entity tickers.
- Crafting jobs run under a microsecond budget: `simulateFor(simTime)` with `craftingCalculationTimePerTick`.
- **Consequence:** replaying block entities will not advance AE2 grids, energy, or crafting CPUs.
  Options: (a) call the same level/server tick entry points during replay (fragile), (b) integrate with AE2's tick
  handler, (c) declare unsupported. For v1: (c).

### 7.3 Mekanism (`1.21.x`) — replay-friendly, but recursion hazard

```java
// mekanism/common/tile/base/TileEntityMekanism.java
public static void tickServer(Level level, BlockPos pos, BlockState state, TileEntityMekanism tile) {
    if (tile.hasBounding && tile.syncMasterToBounding) { ... }
    tile.frequencyComponent.tickServer(level, pos);
    if (tile.supportsUpgrades()) tile.upgradeComponent.tickServer();
    if (tile.hasChunkloader) ((IChunkLoader) tile).getChunkLoader().tickServer();
    if (tile.isActivatable()) { ...updateDelay...setBlockAndUpdate... }
    boolean sendUpdatePacket = tile.onUpdateServer();
    ...
}
```

- Invoked from its `BlockEntityTicker` ⇒ covered by the replay engine.
- **`hasChunkloader`** (Anchor Upgrade) means a block entity can force-load chunks. Catch-up must never allow a target to
  ticket-load new chunks, or one anchor can walk the queue across the world.

### 7.4 Policy matrix

| Tier | Systems | Engine |
|---|---|---|
| Exact-ish | furnaces/smoker/blast furnace, brewing, campfires, crops, stems, vines, bamboo/cactus/sugar cane, saplings (stage only), copper, baby growth, breeding cooldown, chicken eggs | statistical |
| Replay | Create kinetics, hoppers *if enabled*, modded `BlockEntityTicker` machines, spawners | bounded replay + remaining-debt persistence |
| Never | redstone/scheduled ticks, mob AI/combat, villagers, fluids, tree generation, leaf decay, chunk loading, AE2 grids (v1) | explicit no-op + documented |

---

## 8. Proposed architecture

```
core/
  clock/     ClockService     gameTime + offset; real-downtime reconciliation; atomic JSON
  stamp/     StampCodec       per-chunk & per-entity "saved at", atomic with the data
  debt/      DebtStore        pending ticks per chunk/entity (in memory + persisted)
  queue/     CatchupQueue     per-dimension deques, readiness gate, budgets, rotation
  budget/    Budget           ops/chunks/entities per tick; worst-tick tracking
engine/
  stat/      HandlerRegistry  capture -> calculate(pure) -> apply; caps; failure isolation
  replay/    ReplayEngine     bounded real ticks through vanilla ticker APIs
  rate/      RateModel        online production sampling -> offline extrapolation
compat/      create/ ae2/ mekanism/ ...   replay-only | stat-only | unsupported
safety/      idempotency, dimension filter, caps, diagnostics (/offline status)
```

### 8.1 Clock

- `now() = overworld.gameTime + offset` — never raw wall clock. `/time set` / `/time add` must not create debt.
- Startup: `downtime = clamp(realMs/50 - recoveredGameTicks, 0, cap)`, `offset += downtime`.
  The subtraction is the crash fix (time already reflected in saved `gameTime` is running time, not downtime).
- Disabled ⇒ clock stands still (`offset -= ΔgameTime`).
- Atomic write (tmp + `ATOMIC_MOVE`); unparsable ⇒ fresh clock, zero debt, loud log.
- `elapsedSince(stamp)`: `<= 0` → 0; future → 0; clamp to global cap.

### 8.2 Stamps

- Chunk: rewrite `LastUpdate` in `ChunkSerializer#write` at `RETURN` = `clock.now() - debt`; read at `#read` `RETURN`,
  unwrap `ImposterProtoChunk`.
- Entity: custom NBT tag, e.g. `offline:saved_at`.
- **Never** store the timestamp in a Fabric attachment or a separate SavedData file: a crash between the two writes gives
  "new state, old timestamp" (double-count) or "old state, new timestamp" (lost time). Atomically co-located is the whole
  point.

### 8.3 Debt

- In-memory `long` on the chunk (interface-injected) and on tracked entities.
- Cleared only after apply + `markUnsaved`; if the chunk unloads first, the debt goes back to disk inside `LastUpdate`
  (`now - debt`), so reloading does not lose or duplicate it.
- **Superseded in the PoC by section 20:** the implemented ledger is downtime-only and stores
  `offlineprogression:stamp` + `offlineprogression:offset_seen`; payable time is
  `clock.offset() - offsetSeen`, not `now() - stamp`.

### 8.4 Three engines

**1. Statistical (default).**

```java
interface BlockHandler<S> {
    S captureState(BlockTarget t, CatchupContext c);              // read-only
    S calculateProgress(S state, long ticks, CatchupContext c);   // pure
    void applyResult(BlockTarget t, S result, CatchupContext c);  // re-validate world
}
```

Poisson draws for random-tick growth; closed-form for furnace/brewing with idle-stretch skipping.
Entity handlers compose: all `capture` first, then all `apply`.

**2. Bounded real-tick replay.**

```
require shouldTickBlocksAt(pos) && all 8 neighbours loaded
snapshot block entities
for be in snapshot:
    ticker = (be.getBlockState().getBlock() as BlockEntityProvider).getTicker(world, state, be.getType())
    repeat min(debt, replayBudget): ticker.tick(world, pos, state, be)
optional: drain only this chunk's scheduled ticks for the same window
debt -= simulated; persist remainder
assert loadedChunkCount unchanged; assert wall time under budget
```

Remaining-debt persistence is the differentiator: prior art caps instead of converging.

**3. Rate model (fallback for unknown farms).**
Sample production while the player is present (items/tick into a container), EWMA, then offline
`min(debt, saturation) × rate`. Must be labelled an estimate in the UI.

### 8.5 Trigger

- `CHUNK_LEVEL_TYPE_CHANGE` → new type is block-ticking or later; plus `CHUNK_LOAD` for chunks that arrive already ticking.
- **Do not** gate correctness on `SERVER_STOPPING`: not called on crash/`kill -9`/window close. Save-time stamps make
  shutdown detection irrelevant.

---

## 9. Production engine vs full-simulation engine

### 9.1 Production invariants

1. Time is paid at most once per chunk/entity.
2. No catch-up may load or generate a chunk (neighbour gate + loaded-count assertion).
3. No handler may create/destroy entities, drop items, or touch another chunk. Output goes into the producing container;
   if full, production stops (same as vanilla).
4. A failing handler is disabled for the session, logged once, never retried per chunk.
5. Every handler is capped twice: category cap and global cap.
6. Whole-chunk atomicity: the budget decides whether to *start* another chunk, not to stop mid-chunk.

### 9.2 Full-simulation internals (what replay must get right)

- TickManager: do **not** call `server.tick()`; call the specific tick functions, otherwise you advance the whole world.
- Chunk must be at block/entity-ticking level with neighbours loaded.
- Order inside a replayed tick should mirror vanilla: scheduled ticks → block entities → (optionally) entities.
- Entities need `ServerWorld#tickEntity`-level treatment and may not be safe to tick without players (AI target lookups).
- Recursion guard: snapshot queue; abort + disable if loaded-chunk count grows.
- Save discipline: mark chunk unsaved; never clear debt before apply.
- Time-slicing: persist remaining debt so 24 h converges across sessions.

### 9.3 Explicit "impossible / impractical" list

| Claim | Status |
|---|---|
| Bit-exact reproduction of arbitrary modded machine output for missed time | **impossible** (unrecoverable state: players, light, neighbours, RNG call order, cross-machine deps) |
| Exact offline redstone without real ticks | **impossible** (persisted discrete event queues, ordering) |
| Mob AI / combat / villager trades offline | **impractical & undesirable** (gameplay, not production) |
| Parallelising a world tick across threads | **unsafe** (single-threaded mutable world state); threads only for pure handler math |
| Keeping chunks loaded while "away" | **impractical** (singleplayer not running; server = forceload + TPS bill) |
| Custom redstone/physics/kinetics engine | **not justified** (no evidence anyone succeeded; all prior art refuses) |

---

## 10. Time, data safety, idempotency rules

### 10.1 Failure-mode table

| Concern | Rule |
|---|---|
| Shutdown detection | Do not depend on it. Stamps are written with the data; only the clock file needs `SERVER_STOPPING`. |
| Crash mid-catch-up | Safe by construction: results are in memory; disk stamp still carries debt ⇒ re-applied. No double-apply because results were never saved. |
| Crash between clock save and chunk save | `downtime` subtracts recovered `gameTime` (Elapsed's `lastGameTime`). |
| `gameTime` anomalies | `/time set`/`/time add` change `dayTime`, not `gameTime`; ignore `dayTime` entirely. |
| System clock jumps | negative → 0; huge forward → global cap (24 h default). |
| Restored backup | chunk stamp may be newer than the clock → `elapsedSince` returns 0. |
| Long absence | global cap + per-category cap; disabled dimensions drop debt instead of banking. |
| Corruption | any parse failure ⇒ fresh clock, zero debt, loud log. Never guess. |
| Daylight cycle | Do not advance `dayTime` by default. |
| Recursive loading | neighbour gate, loaded-count assertion, abort + disable offender. |
| Duplication of items | replay may not spawn/drop/kill; only mutate the target's own state. |

### 10.2 Why chunk NBT beats attachments for the stamp

Fabric attachments are persisted separately from chunk data. Two writes ⇒ two failure windows. Elapsed's `LastUpdate`
trick collapses both into one `CompoundTag` write. The only cost is coupling to a vanilla field — mitigate with
monotonicity checks, drift caps, and a documented fallback behind a config flag.

### 10.3 Idempotency proof sketch

- Stamp and state are one write.
- `debt` is derived from the stamp (`now - stamp`) and cleared only after apply + `markUnsaved`.
- Unload before apply writes `now - debt` ⇒ same debt returns.
- Apply then crash: state lost, debt still on disk ⇒ re-apply is correct (not a duplicate), because the effects were
  lost too.
- Apply then save: new stamp has no debt ⇒ no re-apply.

---

## 11. Performance model and feasibility arithmetic

### 11.1 Work formula

```
ops(chunk) ≈ 1 + n_blockEntities + Σ_sections (16 if scanned)
             + Σ_handledBlocks cost(handler)
```

Elapsed's defaults: `chunksPerTick = 8`, `maxOperationsPerTick = 2048`, `entitiesPerTick = 64`,
`SECTION_SCAN_COST = 16`, `CHECKS_PER_SLOT = 8`.

Throughput at 20 TPS: 160 chunks/s, 40,960 ops/s.

### 11.2 Absence arithmetic (pure arithmetic, no benchmark claimed)

| Absence | Ticks |
|---|---|
| 1 h | 72,000 |
| 8 h | 576,000 |
| 24 h | **1,728,000** |
| 7 d | 12,096,000 |

Replay cost if you tick 1:1:

| Cost per world tick | 24 h absence |
|---|---|
| 0.1 ms | ≈ 173 s |
| 0.5 ms | ≈ 14.4 min |
| 1 ms | ≈ 28.8 min |
| 5 ms | ≈ 2.4 h |

⇒ **anything above ~0.2 ms/tick makes 1:1 replay unusable for 24 h**, which is why statistical + capped replay is the
only viable split. The unknown is the real per-tick cost; §14 exists to measure it before committing budgets.

### 11.3 Memory

- 1 `long` per chunk (debt) + queue entries (pointer + readySince) ≈ tens of bytes per pending chunk.
- No chunk retention: the design must never pin chunks.
- Handler caches keyed by block state must be bounded (Elapsed memoises per-state handlers).

### 11.4 Progress reporting

- `/offline status`: queue sizes, totals caught up, worst tick nanos, longest wait ticks, last burst, disabled handlers.
- Progress persisted as remaining debt, so "resume after logout" is meaningful.

---

## 12. Risks with severity

| # | Risk | Sev | Mitigation |
|---|---|---|---|
| 1 | False precision (players trust estimates) | High | conservative models, caps, "estimated" wording, status command lists non-goals |
| 2 | Recursion / runaway loading (Mekanism anchor, portals, Create) | High | neighbour gate, loaded-count assertion, abort + disable |
| 3 | Modded BE side effects (packets, GUI, capability with null player) | High | server thread only, per-target try/catch, disable on failure |
| 4 | Cross-chunk dependencies (hoppers, multiblocks, AE2 grids) | High | declare unsupported; replay only with full neighbourhood loaded |
| 5 | Clock skew / user clock changes | High | clamp, cap, monotonic guard |
| 6 | Entity duplication/loss during replay | High | no spawn/drop/kill in replay |
| 7 | `LastUpdate` coupling (other tools/mods rewrite it; future repurposing) | Med | monotonicity checks, drift cap, documented fallback |
| 8 | Perf spikes on dense chunks | Med | whole-chunk atomicity is intentional; per-target cost accounting + warning |
| 9 | Singleplayer vs server semantics | Med | explicit mode switch: wall clock for integrated; "no players nearby" for dedicated |
| 10 | Licensing (PolyForm Shield on Elapsed) | Med | clean-room implementation; no code/asset reuse |
| 11 | Determinism expectations | Med | per-handler seeded RNG from `(worldSeed, chunkPos, category, debt)`; unbiased, not identical |
| 12 | `/tick freeze`, `/tick sprint`, `randomTickSpeed=0` | Low | respect `TickManager#shouldTick`; ignore for debt accounting |
| 13 | Save-format drift 1.21.1 → 26.x | Med | version adapter layer (`src/mc21`, `src/mc26` pattern) |

---

## 13. Roadmap

| Phase | Deliverable | Exit criterion |
|---|---|---|
| 0. Measurement (1 wk) | harness measuring µs for `tickBlockEntities` / `tickChunk` on a known chunk; µs per handler | cost table that makes phase 3 budgets non-arbitrary |
| 1. Clock + stamps | `ClockService`, `ChunkSerializer` mixin, `LevelChunk` debt mixin | 100 random `kill -9` cycles: applied debt == expected, never doubled |
| 2. Statistical MVP | furnace + brewing + one crop family; registry with caps + failure isolation | 64-item furnace smelts exactly 64, XP preserved |
| 3. Queue + budget | per-dimension queues, readiness gate, budgets, `/offline status` | 100-chunk backlog drains with no tick > 2× baseline |
| 4. Replay engine | `BlockEntityProvider#getTicker` replay, remaining-debt persistence, recursion guard | Create + Mekanism advance across 3 sessions; loaded-chunk count never grows |
| 5. Rate model | online sampling + offline extrapolation + saturation | unknown farm within stated error band |
| 6. Hardening | entity handlers (aging, eggs), filters, config, docs, chaos tests | 72 h soak: zero corruption, zero unbounded queues |

### Version recommendation

Stay on **1.21.1** for this project: modpack ecosystem (Create/AE2/Mekanism all present), stable internals, mature Fabric
API. The 26.x line no longer needs Yarn (readable `net.minecraft.*` names) but has a thinner ecosystem and faster API
churn. Port later behind a version adapter; budget for the Yarn↔Mojang name translation (Appendix A).

---

## 14. Smallest PoC that de-risks everything

**Goal:** prove three things before writing any handler.

1. Debt survives save/load/crash and is paid exactly once.
2. Real ticking through the vanilla ticker API is cheap enough on realistic machines.
3. Catch-up never loads a chunk.

**Contents (~5 classes, one gradle module):**

- `ChunkSerializerMixin` — write `LastUpdate = clock.now() - debt` at `RETURN` of `write`; read at `RETURN` of `read`
  (unwrap `ImposterProtoChunk`).
- `LevelChunkMixin implements OfflineDebt` — one `long`.
- `Clock` — `gameTime + offset`, `elapsed.json`, atomic move, downtime subtraction.
- `Catchup` — on `CHUNK_LEVEL_TYPE_CHANGE` to `BLOCK_TICKING`: if debt > 0 and 8 neighbours loaded, resolve each block
  entity's ticker via `BlockEntityProvider#getTicker` and call `BlockEntityTicker#tick` exactly `min(debt, 200)` times;
  `debt -= n`; when 0, mark unsaved.
- `/offline poc` — prints debt, simulated ticks, worst nanos.

**Acceptance test:** furnace with 64 raw iron + coal; close world 5 min; reopen.
Expect: exact smelt count, XP preserved, `LastUpdate` advanced, no new chunks loaded, and a µs/tick number for §11.
Then repeat with `kill -9` mid-catch-up and confirm no duplication.

**Decision gate:** if replay cost > ~50 µs per block-entity tick on realistic machines, shift weight to statistical and
rate engines. That is a config/policy change, not a redesign.

---

## 15. Open questions / verification backlog

1. **[U]** Which mod the user meant by "Offline Progression" if not the CurseForge/Elapsed project.
2. **[U]** Exact internals of `SpawnHelper#spawn` (Vineflower NPE). Needed only if mob spawning is ever in scope.
3. **[H]** Whether `World#shouldTickBlockPos` can ever be false for a ticker that is still in the list
   (list appears to be drained on unload/removal). Affects whether the BE replay needs an extra chunk check.
4. **[U]** Whether any loader/other mod already repurposes chunk `LastUpdate`; check on real modpacks before shipping.
5. **[U]** Real per-tick replay cost on a Create-heavy chunk (phase 0).
6. **[U]** AE2 tick-entry-point accessibility for integration (public API vs internal `TickHandler`).
7. **[U]** Behaviour of forceloaded chunks ≥128 blocks from players for random ticks in 1.21.1 — the bytecode says
   "no random ticks"; confirm empirically with a forceload test world.
8. **[U]** Whether `chunk.increaseInhabitedTime` matters for any gameplay system that would need offline modelling
   (it feeds local difficulty / mob spawning scaling).
9. **[U]** Interaction with `/tick sprint` and with mods that call `ServerWorld#tick` themselves.

---

## 16. References

### Vanilla / mappings
- Yarn 1.21.1 mappings: https://github.com/FabricMC/yarn/tree/1.21.1/mappings/net/minecraft
- Official Mojang 1.21.1 server mappings:
  https://piston-data.mojang.com/v1/objects/03f8985492bda0afc0898465341eb0acef35f570/server.txt
- Mapped source browser: https://mcsrc.dev/

### Fabric API (branch `1.21.1`)
- `ServerChunkEvents.java`, `ServerTickEvents.java`, `ServerLifecycleEvents.java`:
  https://github.com/FabricMC/fabric/tree/1.21.1/fabric-lifecycle-events-v1/src/main/java/net/fabricmc/fabric/api/event/lifecycle/v1
- `AttachmentRegistry.java`:
  https://github.com/FabricMC/fabric/blob/1.21.1/fabric-data-attachment-api-v1/src/main/java/net/fabricmc/fabric/api/attachment/v1/AttachmentRegistry.java

### Prior art
- Elapsed / Offline Progression: https://github.com/Romoslayer/Elapsed
  - `Common/src/main/java/dev/romoslayer/elapsed/core/CatchupManager.java`
  - `Common/src/main/java/dev/romoslayer/elapsed/time/ElapsedClock.java`
  - `Common/src/main/java/dev/romoslayer/elapsed/core/Timestamps.java`
  - `Common/src/main/java/dev/romoslayer/elapsed/core/HandlerRegistry.java`
  - `Common/src/main/java/dev/romoslayer/elapsed/config/ElapsedConfig.java`
  - `Common/src/main/java/dev/romoslayer/elapsed/mixin/LevelChunkMixin.java`
  - `Common/src/mc21/java/dev/romoslayer/elapsed/mixin/ChunkSerializerMixin.java`
  - `Fabric/src/mc21/java/dev/romoslayer/elapsed/fabric/ElapsedFabric.java`
  - CurseForge: https://www.curseforge.com/minecraft/mc-mods/elapsed
- Anabiosis: https://github.com/1Aa1k/anabiosis (`CatchupEngine`, `ReplayEngine`, `BlockEntityCatchup`,
  `FarmRateRecorder`, `SimRegionManager`)
- Missed Time: https://github.com/Buuz135/Missed-Time (`RecoveryManager`, `MissedTimeSavedData`, `ServerLevelMixin`)
- The Block Keeps Ticking: https://github.com/MagicJinn/The-Block-Keeps-Ticking (`WorldSimulator`, `ChunkSimScheduler`,
  `TickingCalculator`, `TickingObject`)
- TimeTick: https://github.com/Luzyvert/timetick (`TimeTick`, `CachedChunkData`)

### Compatibility
- Create `mc1.21.1/dev`: `foundation/blockEntity/SmartBlockEntity.java`,
  `content/kinetics/base/KineticBlockEntity.java`, `content/contraptions/Contraption.java`
- AE2 `1.21.1`: `appeng/hooks/ticking/TickHandler.java`, `appeng/me/Grid.java`
- Mekanism `1.21.x`: `mekanism/common/tile/base/TileEntityMekanism.java`

---

## 17. Appendix A — Yarn 1.21.1 ↔ Mojang name table (for reading newer mods)

| Yarn 1.21.1 | Official Mojang |
|---|---|
| `net.minecraft.server.world.ServerWorld` | `net.minecraft.server.level.ServerLevel` |
| `net.minecraft.world.chunk.WorldChunk` | `net.minecraft.world.level.chunk.LevelChunk` |
| `net.minecraft.world.chunk.ChunkSection` | `net.minecraft.world.level.chunk.LevelChunkSection` |
| `net.minecraft.world.World` | `net.minecraft.world.level.Level` |
| `net.minecraft.server.world.ServerChunkManager` | `net.minecraft.server.level.ServerChunkCache` |
| `net.minecraft.server.world.ServerChunkLoadingManager` | `net.minecraft.server.level.ChunkMap` |
| `net.minecraft.server.world.ChunkTicketManager` | `net.minecraft.server.level.DistanceManager` |
| `net.minecraft.server.world.ChunkLevelType` | `net.minecraft.server.level.ChunkLevelType` |
| `net.minecraft.server.world.ChunkLevels` | `net.minecraft.server.level.ChunkLevel` |
| `net.minecraft.world.SpawnHelper` | `net.minecraft.world.entity.NaturalSpawner` |
| `net.minecraft.entity.SpawnGroup` | `net.minecraft.world.entity.MobCategory` |
| `net.minecraft.util.Identifier` | `net.minecraft.resources.ResourceLocation` |
| `net.minecraft.world.GameRules.RANDOM_TICK_SPEED` | `net.minecraft.world.level.GameRules.RULE_RANDOMTICKING` |
| `net.minecraft.block.entity.BlockEntity` | `net.minecraft.world.level.block.entity.BlockEntity` |
| `net.minecraft.block.entity.BlockEntityTicker` | `net.minecraft.world.level.block.entity.BlockEntityTicker` |
| `net.minecraft.block.BlockEntityProvider#getTicker` | `net.minecraft.world.level.block.EntityBlock#getTicker` |
| `net.minecraft.world.tick.WorldTickScheduler` | `net.minecraft.world.ticks.LevelTicks` |
| `net.minecraft.world.tick.TickManager` | `net.minecraft.world.TickRateManager` |
| `net.minecraft.world.PersistentState` | `net.minecraft.world.level.saveddata.SavedData` |
| `net.minecraft.world.PersistentStateManager` | `net.minecraft.world.level.saveddata.SavedDataStorage` |

**Name-drift trap #1:** Yarn's `ServerWorld#shouldTick(ChunkPos)` is official
`ServerLevel#isPositionTickingWithEntitiesLoaded(long)`, while Yarn's `ChunkMap#shouldTick(ChunkPos)` is official
`ChunkMap#anyPlayerCloseEnoughForSpawning(ChunkPos)`. Two different `shouldTick` names, two completely different meanings.

**Name-drift trap #2:** Yarn's `aqu.a(long)` corresponds to official `ServerLevel#shouldTickBlocksAt(long)` =
`DistanceManager#shouldTickBlocks` (ticket level), *not* the world-level predicate `World#shouldTickBlocksInChunk`.

---

## 18. Appendix B — 1.21.1 API traps that will bite a port

1. `ServerChunkEvents.FULL_CHUNK_STATUS_CHANGE` does not exist on 1.21.1 → use `CHUNK_LEVEL_TYPE_CHANGE`
   (`ChunkLevelType`).
2. There is no generic `BlockEntity#tick()`. Use `BlockEntityProvider#getTicker(World, BlockState, BlockEntityType)`
   then `BlockEntityTicker#tick(World, BlockPos, BlockState, BlockEntity)`.
3. `ChunkSerializer#read` returns a `ProtoChunk`; the live chunk is `ImposterProtoChunk#getWrapped()`.
4. `World#tickBlockEntities` is not public API in the sense of "call it whenever you like": it is gated by
   `TickManager#shouldTick()` and the 300-tick idle rule in `ServerWorld#tick`. Direct calls bypass both — which is what
   you want, but then you own the invariants.
5. `WorldTickScheduler` is constructed with a `LongPredicate`; in `ServerWorld` both block and fluid schedulers use
   `isPositionTickingWithEntitiesLoaded`, so scheduled ticks are *not* merely "chunk loaded".
6. `ItemStack`/`RecipeManager` APIs differ between 1.20.1 and 1.21.1 (`getRecipeRemainder`, registry access threading) —
   keep recipe-dependent handlers behind a version seam.
7. Singleplayer: `IntegratedServer` pauses when the pause menu is open; `pause-when-empty-seconds` pauses an empty
   dedicated server. Never infer "away time" from `getGameTime()`.

---

## 19. Implementation addendum (2026-12-15)

A furnace-only PoC now exists under `src/main/java/dev/idlemod/offlineprogression/`
(`offlineprogression-0.1.0.jar`). It implements the reconciler's clock, per-chunk ledger, budgeted
queue, replay-handler seam, diagnostics, mixins and `/offline status|simulate|catchup`.

### Verified in the PoC

- Furnace replay by the real ticker: `/offline simulate 1` paid exactly 1200 ticks and produced
  `CookTime=0`, `BurnTime=401`, 1 ingot, `RecipesUsed={"minecraft:iron_ingot_from_smelting_raw_iron":1}`.
- Fuel-limited and bulk cases: 24,000 ticks gives 1 ingot and exhausted fuel; 36,000 ticks gives
  64 ingots, `RecipesUsed ...:64`, fuel exhausted (the 9th coal never ignites because the 64 raw
  iron run out while 8 coal burn).
- Live-vs-replay parity: `/tick rate 1000` + `/tick step 6000t` and a 6000-tick replay produced
  byte-identical furnace NBT (30 ingots, 34 raw iron, 6 coal, `BurnTime=400`, `CookTime=0`).
- (These 2026-12-15 results predate the downtime-only ledger, epochs and quiescence fast-forward;
  see section 20 for the re-run results under the hardened time model.)
- Crash/idempotency: 12,000 ticks, five hard kills after `save-all flush`, natural downtime zeroed;
  final state was 60 ingots and 4 raw iron (control: 60 / 4), with only 56 extra live startup ticks
  (`BurnTime=745` vs control 801), no double replay and no handler errors.
- No chunk loads: `loadedChunks=49` before and after catch-up.
- Clock edges: missing file -> offset 0; truncated file -> loud reset, offset 0, no replay;
  `lastRealMillis` in the future -> zero downtime; manipulated 5-minute downtime increased offset
  by exactly the computed ticks (replay accounting under the hardened model: see section 20).
- Stamps persist with state: `SERVER_STOPPING` and `BEFORE_SAVE` mark active chunks dirty before
  shutdown/save. The earlier 50-tick restart gap disappeared when `SERVER_STOPPING` was included
  (shutdown unloads chunks before `BEFORE_SAVE` runs), so idle live ticks are no longer replayed
  unnecessarily. Paid, forfeited and baselined stamps also dirty their chunk, so an unsupported
  chunk that unloads before the next save does not forfeit the same debt again after restart.
- The dirty-all-active-chunks rule makes shutdown/save-all serialize every loaded chunk; this is a
  deliberate correctness-over-cost tradeoff for the PoC, not a production billing model.

### Corrections / new facts from implementation

- `ServerChunkLoadingManager#save(true)` (the `save-all flush` path) calls `save(Chunk)` directly,
  so the 10 s per-chunk save throttle in `save(ChunkHolder)` does not apply to a flush. A stale
  stamp after flush+stop came from chunks being unloaded before `BEFORE_SAVE`, not from the throttle.
- Active chunks must be dirtied at `SERVER_STOPPING`; `BEFORE_SAVE` alone is too late for chunks
  unloaded during the shutdown delay loop.
- `/tick step` uses `TimeArgumentType`: a bare number is seconds, so the tick form is
  `/tick step 6000t`.
- `data merge block` bypasses `AbstractFurnaceBlockEntity#setStack`, the only vanilla place that
  computes `CookTimeTotal`; test NBT must include `CookTimeTotal:200s`.
- `/setblock` with the same block keeps the old block entity; clear to air before resetting a furnace.
- `drainMsWorst` is a soft-deadline diagnostic. JIT/GC outliers of tens of milliseconds were
  observed; the hard limits are 4096 ticks per world tick, 128 ticks per chunk visit and 64
  productive visits.

### Still impossible / impractical for this PoC

- Block entities that read absolute time (`BeaconBlockEntity`, `ConduitBlockEntity`) cannot be
  replayed with this tick loop without a time shim.
- Create needs the whole connected kinetic network replayed together, plus packet/sound suppression
  and careful stress/overstress handling. Single-block replay is wrong.
- Entities, mob spawning, random ticks, redstone, hoppers and scheduled ticks are not simulated.
- Third-party mods that rely on vanilla `LastUpdate` are not adapted; this PoC uses a namespaced
  stamp and leaves vanilla data untouched.
- No concurrency lock for the same world opened twice; singleplayer/single-server first.

### Next validation

- Blast furnace and smoker parity (same `AbstractFurnaceBlockEntity` base, not yet runtime-tested).
- Let a real player world run through an integrated-server pause/quit cycle, not just a dedicated
  server.
- Stress the queue with many loaded chunks, then measure tick-time and memory under a 24 h cap.
- Only after that: statistical rate capture/apply for unsupported blocks, entity replay policy, and
  a config/opt-out layer.

---

## 20. Time-model hardening: downtime-only ledger, epochs, quiescence (2026-12-16)

User decisions implemented:

1. **Only server downtime counts as offline progress.** Online time while a chunk is unloaded or
   non-block-ticking (or while the game is running normally) no longer progresses it. No config
   switch yet.
2. **Per-BE epoch snapshot** so machines placed after downtime accrued do not inherit old debt.
3. **Quiescence fast-forward** so idle machines settle the remaining downtime without tick-by-tick
   replay.

### Implemented model

- Clock: `now() = overworld.getTime() + offset`; `offset` increases only by computed downtime on
  `SERVER_STARTED` and by `/offline simulate N` (`N * 1200`). Online ticks never touch `offset`.
- Ledger keys persisted atomically with the chunk: `offlineprogression:stamp` and
  `offlineprogression:offset_seen` (missing `offset_seen` reads as sentinel `-1` -> baseline on
  load, fail-closed migration for old-PoC chunks).
- Payable debt: `owed = clock.offset() - entry.offsetSeen()`.
- Live ticks (TAIL of `World#tickBlockEntities`) advance `stamp += 1` only, never `offsetSeen`.
- Replay pays one tick at a time: `stamp += done`, `offsetSeen += done`; when `offsetSeen >= offset`
  settle `stamp = now`, `offsetSeen = offset`, mark chunk dirty, dequeue. Partial payments persist
  at each mutation (dirty chunk) so crashes/restarts do not re-pay or lose the remainder.
- Drain with `owed == 0` settles `stamp = now` if different (absorbs online time spent unloaded),
  no paid / fast-forward / forfeit counters.
- Baseline rule (no catch-up, no counters): `stamp <= 0 || stamp < enabledSince || stamp > now ||
  offsetSeen < 0 || offsetSeen > offset` -> `stamp = now`, `offsetSeen = offset`, mark dirty.
  Valid load with `offsetSeen == offset` also settles `stamp = now`.
- Per-BE epoch: `ChunkLedger.Entry` stores a sorted `long[]` of `BlockPos.asLong()` captured at
  `CHUNK_LOAD` from `WorldChunk#getBlockEntities()` filtered by non-removed + handler `supports`.
  Replay only ticks BEs whose position is in the epoch; null/empty epoch -> `Outcome.none()` ->
  forfeit `owed`. `/offline simulate` calls `refreshEpochs` before adding ticks: chunks with
  `offsetSeen >= offset` or `< 0` are re-snapshotted; chunks with `0 <= offsetSeen < offset`
  (unpaid downtime) keep the frozen epoch.
- Quiescence: `ReplayHandler.isQuiescent(ServerWorld, BlockEntity)`; `FurnaceReplay` implements it
  using new `AbstractFurnaceBlockEntityAccessor` mixin (`burnTime`, `cookTime`, `matchGetter`,
  `getFuelTime`) plus an exact mirror of 1.21.1 `canAcceptRecipeOutput` (checks
  `furnace.getMaxCountPerStack()`, `output.getMaxCount()`, `result.getMaxCount()`). Quiescent iff
  `burnTime == 0 && cookTime == 0` and cannot ignite (no input; no fuel or `getFuelTime <= 0`; no
  recipe match via `matchGetter.getFirstMatch(SingleStackRecipeInput, world)`; or output cannot
  accept the result). Slot indices 0/1/2 hardcoded (protected constants not accessible from handler
  package).
- Drain outcomes in `CatchupService.replayChunk`: `NONE` (no eligible BE + required epoch) ->
  settle + `unhandledChunks++` + `forfeitedTicks += owed`; `QUIESCENT` (all eligible quiescent) ->
  settle + `fastForwardedTicks += owed`; `ACTIVE` -> replay non-quiescent handlers, chunk advances
  `min(done)` over active handlers capped by `maxTicks`; exception in `isQuiescent` logs,
  `handlerErrors++`, treats as non-quiescent; exception in replay/log -> `NONE` forfeit.
- Quiescence is re-checked each drain visit; a visit still replays up to 128 ticks without stopping
  mid-batch, so up to ~127 trailing no-op ticks may be counted as paid before the next visit
  fast-forwards. Invariant: over a chunk with eligible machines, `paidTicks + fastForwardedTicks`
  equals the downtime accounted; chunks with no eligible BE add `forfeitedTicks`.
- Status additions: `offsetSeen=`, `owed=` in player chunk; `fastForwardedTicks=` in diag.
- New regression probe found and fixed a real retroactive-placement bug in the old model: a furnace
  placed after `/offline simulate 50` in the same chunk received 64 ingots + 64 recipes. With the
  epoch filter it receives zero progress.
- New regression script `test-time-model.ps1` (in temp tools dir) has four sessions:
  1. online-unloaded time pays 0 (far forceload chunk, `forceload remove`, +302 game ticks online
     while unloaded, reload; `offset=0`, paid/ff/forfeit = 0; furnace retained only its few live
     pre-unload ticks);
  2. quiescence fast-forward across four chunks (no fuel / no input / full output / mixed
     active+quiescent): `/offline simulate 10` -> `paidDelta=1664`, `ffDelta=46336`, total 48000;
     quiescent furnace NBT unchanged; mixed active furnace smelted 1 ingot, RecipesUsed 1;
  3. mid-catch-up placement: debt 60000, old furnace 64 raw + 9 coal -> paid 12928, ff 47072,
     64 ingots, 1 coal left, new furnace placed mid-catch-up untouched (0 ingots);
  4. furnace placed before save/restart with edited clock (120 s real gap, downtime 3104) ->
     paid 1664, ff 1440, sum == downtime, 1 ingot, RecipesUsed 1 (epoch captured from chunk NBT on
     fresh load).

### Re-run acceptance results under the hardened model (all passed)

- `run-smoke.ps1`: Test A `paidTicks=1200`, `ff=0`, BurnTime 401; Test B `paidDelta=1664`,
  `ffDelta=22336`, accounted 25200, 1 ingot, fuel exhausted; Test C `paidDelta=12928`,
  `ffDelta=23072`, accounted 61200, 64 ingots, 1 coal left (`RecipesUsed ...:64`); natural downtime
  start 2: downtime 1003, paid 1003, ff 0, ingot smelted; start 3: new downtime 701, paid 512 +
  ff 189 == 701, no double smelt.
- `test-clock.ps1`: 5-minute downtime -> downtime 6706, paid 1664 + ff 5042 == 6706; corrupt clock
  -> offset 0, paid 0, ff 0; backwards clock -> offset unchanged, paid 0, ff 0.
- `test-parity.ps1`: live 6000 ticks paid 0; replay 6000 ticks paid 6000; furnace NBT identical
  (30 ingots, 34 raw, 6 coal, BurnTime 400, CookTime 0, RecipesUsed 30).
- `test-crash.ps1`: control 60 ingots, BurnTime 801; crash cycles monotonic 60 ingots, no double
  replay; final BurnTime 759, CookTime 42 (42 live startup ticks across restarts), 4 raw iron.
- `probe-midcatchup.ps1`: new furnace 64 raw + 9 coal untouched, 0 ingots; paid 0, fastForwarded
  60000.
- Implementation note from Session 1 debugging: `loadedChunks` from
  `ServerChunkManager#getTotalChunksLoadedCount()` did not drop after `forceload remove` even though
  `execute if loaded` showed the far chunk unloaded; ledger `active` (CHUNK_LOAD/UNLOAD) and
  `execute if loaded` are the reliable unload signals in tests. `tick freeze` also stops chunk
  unloading, so unload tests must run unfrozen.

### Known caveats / limitations of this model

- Epoch identity is positional: replacing a supported BE with a same-type BE at the same position
  during a catch-up window is indistinguishable from the original.
- Batch-boundary over-payment: up to 127 trailing no-op ticks can count as paid before quiescence is
  detected at the next visit (paid + fastForwarded still equals accounted downtime).
- Quiescence assumes no external changes (players/hoppers/redstone) in a chunk while it is not
  being ticked; any change to a loaded chunk outside replay would need a way to invalidate the
  assumption.
- Online-unloaded time deliberately does not progress (user decision; no config switch yet).
- Same as before: furnace-only, no entities/mobs/random ticks/redstone/hoppers, no Create/AE2,
  single-writer assumption on the world.

## 21. Correctness hardening: replay atomicity, persistent typed epochs, vanilla type whitelist (2026-12-16)

Architecture-review follow-up. Scope kept minimal per user decision: fix the two correctness
issues, tighten the handler type gate, add regression tests, preserve all existing behaviour.

### 21.1 Lockstep replay atomicity

- `ReplayHandler` contract changed from batch `long replay(world, be, maxTicks)` to a pre-check +
  single-tick contract:
  - `boolean canTick(ServerWorld, BlockEntity)`: pure, no mutation; true only if one tick can be
    applied right now.
  - `void tickOnce(ServerWorld, BlockEntity)`: applies exactly one tick; may throw on failure.
  - `supports` and `isQuiescent` unchanged in role; `FurnaceReplay.isQuiescent` now returns false
    for unsupported block entities.
- `CatchupService.replayChunk` classifies eligible non-quiescent BEs into an active list, then
  steps the chunk in lockstep:
  - Before each step every active BE is pre-checked with `canTick`. If any returns false or throws
    (logged, `handlerErrors++`), the step is abandoned before ticking anything and chunk replay
    stops.
  - Otherwise `tickOnce` is called exactly once on every active BE for that step. If one throws,
    the error is logged and `handlerErrors++`, the remaining active BEs still receive that step's
    tick, the step is counted once, and chunk replay stops after that step (a tick that threw is
    never re-run).
  - `done` increments once per completed step and is returned as `Outcome.active(done)`. The
    drain's `Math.min(outcome.done(), max)` cap was removed; the ledger advances by exactly `done`
    (`stamp += done`, `offsetSeen += done`, `paidTicks += done`). The old `min(done)` over
    per-handler counts (which could tick one BE further than the ledger recorded and cause
    double-replay/forfeit) is gone. `ACTIVE` with `done == 0` still forfeits remaining `owed`.
  - Active BEs that become quiescent mid-visit keep receiving no-op ticks for the rest of that
    visit (safe for furnaces; up to 127 trailing no-op ticks can be counted as paid, unchanged);
    they drop out at the next visit's quiescence classification.
- `FurnaceReplay`:
  - `supports`: requires `AbstractFurnaceBlockEntity` and exact type identity with
    `BlockEntityType.FURNACE`, `BlockEntityType.SMOKER`, or `BlockEntityType.BLAST_FURNACE`.
    Modded subclasses that merely extend `AbstractFurnaceBlockEntity` are rejected because they
    may override the ticker/fields.
  - `canTick`: supports + not removed + `world.getBlockEntity(pos) == furnace` + block is
    `BlockEntityProvider` + `getTicker(world, state, type)` non-null.
  - `tickOnce`: re-reads the block state (the furnace flips `LIT`), resolves the ticker via the
    block's `BlockEntityProvider#getTicker`, invokes `ticker.tick(world, pos, state, furnace)`
    once; throws `IllegalStateException` if the BE is no longer tickable.
- Fault-injection caveat: canTick-false and tick-throw paths were verified by review, not by an
  external test hook (no test-only injection API added). Lockstep accounting itself is covered by
  H1 (multiple active BEs in one chunk all receive the ledger's 1200 paid ticks).

### 21.2 Persistent typed epoch

- `ChunkLedger.EpochEntry(long pos, Identifier type)` replaces the positional `long[]` epoch.
  `pos` is `BlockPos.asLong()`, `type` is `Registries.BLOCK_ENTITY_TYPE.getId(be.getType())`
  (entries with null id are skipped). Sorted by `(pos, type)`. Defensive copy on `setEpoch`.
- Eligibility in `replayChunk` uses `epochContains(epoch, be)`: both position and type id must
  match. A different-type replacement at the same position (furnace -> smoker) no longer matches.
- Persistence: chunk NBT root key `offlineprogression:epoch`, an `NbtList` of compounds
  `{pos: long, type: string}` (e.g. `{pos: 2759774226845636, type: "minecraft:furnace"}`), written
  by `writeStamp` whenever the entry has a non-null epoch (including an empty list, which
  distinguishes "captured, no eligible machines" from legacy/unknown). `stampsWritten` semantics
  unchanged. Verified by decoding saved region NBT (chunk 627,627 held the epoch list, stamp 44,
  offset_seen 0 while catch-up was pending).
- Read: `readStamp` parses the key only when the in-memory epoch is still null, so within a session
  a same-session reload of older NBT never replaces a newer frozen epoch; a fresh server start
  loads the persisted epoch. Absent key = `null` (legacy/unknown); malformed key type, malformed
  entry (missing/wrong pos/type), or unparsable identifier = logged warning + empty epoch (fail
  closed).
- Epoch lifecycle rules:
  - `captureEpoch` (CHUNK_LOAD): if epoch is non-null and clock ready and `0 <= offsetSeen <
    offset` (unpaid owed pending) -> keep the frozen/persisted epoch. If epoch is non-null and the
    clock is not ready (spawn chunks can load before `SERVER_STARTED`) -> keep it and let
    `refreshEpochs` decide. Otherwise snapshot live. Whenever the snapshot changes the epoch the
    chunk is marked dirty so the change is persisted.
  - `refreshEpochs(world)`: skips chunks with `0 <= offsetSeen < offset` (pending owed keeps frozen
    epoch); re-snapshots all other active chunks and marks the chunk dirty when the epoch changed.
    Called on `SERVER_STARTED` (after `CLOCK.onServerStarted` and `DIAG.reset`), on
    `SERVER_STOPPING` and `BEFORE_SAVE` (before `LEDGER.markActiveDirty` + `CLOCK.save`), and by
    `/offline simulate` before synthetic downtime is added.
  - New chunks get `stamp = now, offsetSeen = offset` via `onChunkLoad` baseline; `captureEpoch`
    snapshot includes block entities present at load.
- Remaining caveat (inherent, unchanged): same-position **same-type** replacement during the
  catch-up window, and item insertion into an epoch-eligible machine during the window, are not
  detected. Legacy chunks with no persisted epoch fall back to a live snapshot on first load.

### 21.3 New regression script and results

- New script `%TEMP%\opencode\tools\test-hardening.ps1` (three sessions; server dir
  `server-hardening`, port 25571):
  - **H1 lockstep + type whitelist:** spawn chunk with 2 furnaces (raw_iron+coal), 1 blast furnace
    (raw_iron+coal, CookTimeTotal 100), 1 smoker (beef+coal, CookTimeTotal 100), 1 no-fuel furnace;
    `/offline simulate 1` while frozen. Result: `paidTicks=1200`, `fastForwardedTicks=0`,
    `handlerErrors=0`; both furnaces 1 ingot / BurnTime 401 / CookTime 0 / RecipesUsed 1; blast
    furnace and smoker each 1 product / BurnTime 0 / CookTime 0 / RecipesUsed 1 (coal burns 800
    ticks at double speed, then quiescent); no-fuel furnace untouched.
  - **H2 typed epoch across unload/reload:** `forceload add 10000 10000` (25 far chunks; border
    chunk (627,627) loaded FULL but not block-ticking -> deferred). Old furnace at
    (10040,-60,10040); `/offline simulate 1` -> border chunk owed 1200, paid=0/ff=0. Replace it
    with a smoker at the same position and add a new furnace at (10041,-60,10041) in the same
    chunk; `forceload remove` far area (active 74 -> 49; chunk NBT saved with frozen epoch), then
    re-add (still deferred, paid=0). Freeze + `forceload add 10040 10040` + repeated
    `/offline catchup` until the promoted chunk is processed: preserved typed epoch
    `[{pos=...,minecraft:furnace}]` matches neither the smoker nor the new furnace -> target chunk
    NONE-forfeits 1200 plus its two empty-epoch ring neighbours 1200 each (`forfeitedDelta=3600`,
    `unhandledDelta=3`), `paidTicks=0`, `fastForwardedTicks=0`, `handlerErrors=0`; smoker and new
    furnace untouched (raw_iron 1, coal 1, 0 ingots, BurnTime 0, RecipesUsed {}).
  - **H3 typed epoch across server restart:** old furnace F1 at (10040,-60,10040) before the debt,
    `/offline simulate 1`, F2 placed at (10041,-60,10041) after; `save-all flush`, stop. Saved
    chunk NBT verified: `offlineprogression:epoch=[{pos=2759774226845636,type="minecraft:furnace"}]`,
    `offset_seen=0`, `stamp=44`; clock offset=1200. Clock `lastRealMillis` moved 1h into the future
    -> restart downtime 0, offset unchanged 1200. After restart the target chunk is still deferred
    (`paid=0`, `ff=0`, F2 untouched). Freeze + `forceload add 10040 10040` + repeated
    `/offline catchup`: preserved epoch replays F1 only -> `paidTicks=1200`,
    `fastForwardedTicks=0`, `handlerErrors=0`, F1 1 ingot / BurnTime 401 / CookTime 0 /
    RecipesUsed 1; F2 untouched (raw_iron 1, coal 1, 0 ingots, BurnTime 0); ring neighbours
    forfeited 2400.
- Test-harness notes: while `/tick freeze` is active gameTime does not advance, so deferred
  `retryAt` backoff never elapses; `/offline catchup` (which calls `enqueueLoaded` and resets
  `retryAt`) must be used to drain. Promoting a border chunk to block-ticking can stall the server
  thread for ~1s while chunks load/upgrade, so tests poll `/offline catchup` + status instead of
  using fixed sleeps. `run-smoke.ps1` START 3 had a pre-existing race (read `$srv.All` for the
  `downtime=` log before draining stdout after `Done`); fixed by adding `Read-McAvailable` before
  the scan (same as START 2).

### 21.4 Full regression suite results against the new jar (2026-12-16)

All passed:

- `test-hardening.ps1`: H1, H2, H3 passed.
- `test-time-model.ps1`: all 4 sessions passed (online-unloaded pays 0; quiescence ff 1664+46336;
  mid-catch-up old 12928 paid + 47072 ff, new furnace untouched; natural downtime restart
  1664+1440 == 3104, 1 ingot/RecipesUsed 1).
- `probe-midcatchup.ps1`: new furnace 0 ingots; paid 0, fastForwarded 60000.
- `run-smoke.ps1`: A (paid 1200, BurnTime 401), B (paidDelta 1664, ffDelta 22336, accounted
  25200), C (paidDelta 12928, ffDelta 23072, accounted 61200, 64 ingots, 1 coal), natural downtime
  start 2 (downtime 1682, paid 1664 + ff 18, 1 ingot) and start 3 (downtime 714, ff 714, no double
  smelt).
- `test-clock.ps1`: 5 min downtime (6740 -> paid 1664 + ff 5076), corrupt clock (offset 0, no
  paid/ff), backwards clock (no paid/ff).
- `test-parity.ps1`: live 6000 ticks vs replay 6000 ticks byte-identical (30 ingots, 34 raw, 6 coal,
  BurnTime 400, CookTime 0, RecipesUsed 30).
- `test-crash.ps1`: 5 hard-kill cycles, monotonic 60 ingots, never exceeds control, final 60 ingots
  / 4 raw / BurnTime 715 (86 live startup ticks), no double replay.

Modified sources: `ReplayHandler.java`, `FurnaceReplay.java`, `CatchupService.java`,
`ChunkLedger.java`, `OfflineProgression.java`. README updated (typed persisted epoch, lockstep
atomicity, type whitelist, hardening test results, remaining caveats).

## 22. Brewing Stand replay + developer catch-up logging (2026-12-16)

### 22.1 Brewing Stand ticker investigation (1.21.1 Yarn bytecode)

`BrewingStandBlockEntity#tick(World, BlockPos, BlockState, BrewingStandBlockEntity)` reads no
absolute time: it uses only `brewTime`, `fuel`, inventory slots 0-4, the world's
`BrewingRecipeRegistry`, transient `slotsEmptyLastTick`, and writes the three bottle block-state
properties (`has_bottle_0..2`) and `markDirty`. Findings:

- `fuel <= 0` and slot 4 holds `minecraft:blaze_powder` -> consumes one blaze powder and sets
  `fuel = 20` **before** checking recipes (persistent state change even with no valid potion).
- `fuel > 0` and `canCraft` -> when `brewTime == 0` starts a 400-tick brew.
- `brewTime > 0` -> decrements each tick; on reaching 0 calls `craft` (applies recipes, decrements
  ingredient, handles recipe remainders via `ItemScatterer.spawn`, calls
  `world.syncWorldEvent(1035, pos, 0)`) and refreshes bottle state.
- `canCraft` requires a non-empty ingredient in slot 3 accepted by
  `registry.isValidIngredient(ingredient)` and at least one potion slot 0-2 where
  `registry.hasRecipe(potion, ingredient)`.
- `BrewingStandBlock#getTicker` returns the ticker only for `BlockEntityType.BREWING_STAND` on the
  server (null on client).
- `BrewingStandBlock.onStateReplaced` early-returns for same-block state changes, so bottle
  property updates do not drop inventory. No vanilla brewing ingredient has a recipe remainder, so
  replay emits no item entities; the 1035 world event is a client-sync level event only.
- `slotsEmptyLastTick` is transient (null after load); the first tick may write the bottle block
  state once, then stays a no-op.
- `BrewTime` NBT is a short; `Fuel` is a byte; `itemBrewing` is derived from slot 3 while
  `BrewTime > 0`.

**Quiescence contract (`BrewingStandReplay#isQuiescent`)**: quiescent iff `brewTime == 0`, no
auto-refuel is possible (`fuel > 0` or slot 4 is not blaze powder), and not (`fuel > 0` and
`canCraft` using the live `BrewingRecipeRegistry`). `canCraft` is mirrored from bytecode using the
public inventory `getStack` and the recipe registry.

**Safety gate**: `supports` accepts only the exact vanilla `BrewingStandBlockEntity` class with
`BlockEntityType.BREWING_STAND`; `isQuiescent`/`canTick`/`tickOnce` additionally require the block
at the position to be the exact vanilla `BrewingStandBlock` class (a custom block hosting a vanilla
brewing stand BE is rejected/forfeited, never fast-forwarded). `canTick` mirrors the furnace
contract: supported, not removed, `world.getBlockEntity(pos) == stand`, block is a
`BlockEntityProvider`, and its ticker is non-null. `tickOnce` re-reads block state each tick
(bottle properties flip) and invokes the ticker returned by the block.

New sources: `handler/BrewingStandReplay.java`, `mixin/BrewingStandBlockEntityAccessor.java`
(`@Accessor("brewTime")`, `@Accessor("fuel")`, registered in `offlineprogression.mixins.json`),
`ReplayHandler#id()` default plus `FurnaceReplay#id()="furnace"` and
`BrewingStandReplay#id()="brewing_stand"`. Registered after `FurnaceReplay` in
`OfflineProgression.onInitialize`.

### 22.2 Developer catch-up report (`ProgressReporter`)

New `ProgressReporter` (`OfflineProgression.REPORT`), enabled by default in this development build.
One episode accumulates across drain calls for a catch-up run and is flushed when all dimensions
are idle, when a drain made no productive progress (stalled), after a 200-tick game-time timeout,
on a no-data startup grace of 100 ticks, or by `/offline catchup` (`flush`). Chat output: a 4-line
summary first, then optional per-chunk detail lines (default on; at most 12 chunks/episode and 8
block-entity events/chunk, with omission notes). Online players get the lines via
`ServerPlayerManager#broadcast`; if nobody is online yet (integrated server startup), lines are
pending and delivered to the first player on `ServerPlayConnectionEvents.JOIN` (`handler.player`).
The 4 summary lines are always logged at INFO; the same capped detail lines sent to chat are also
logged at DEBUG. Summary fields:

- offline time: credited ticks formatted as duration, plus real elapsed ticks, recovered ticks and
  synthetic ticks (`SimClock.lastDowntimeTicks()/lastRealElapsedTicks()/lastRecoveredTicks()`);
- `owed`, `processed`, `paid`, `fast-forwarded`, `forfeited` ticks;
- chunks recorded, paid/quiescent/forfeited/error counts, and ticks per handler id;
- elapsed processing ms and remaining debt (ticks and chunks across worlds from the live ledger).

Per-block-entity events recorded by `CatchupService.replayChunk`: `skipped (removed)`,
`skipped (not in epoch)`, `unsupported (no handler)`, `skipped (quiescent)`, `failed
(canTick=false / canTick threw / tick threw)`, `replayed <n>t` with handler id. Chunk outcomes:
`paid`, `quiescent`, `forfeited`, `error` (with exception simple name), plus owed/paid/ff/forfeit
and elapsed ms.

Commands: `/offline devlog` (status), `/offline devlog on|off` (master toggle, default on),
`/offline devlog details on|off` (per-chunk chat details, default on; server log detail lines at
DEBUG are unaffected). `/offline simulate` calls `REPORT.onSyntheticDowntime(ticks)`; `/offline
catchup` flushes after draining.

### 22.3 Runtime verification (`test-brewing.ps1`, 2026-12-16)

Test server dirs `server-brewing` (port 25574) and `server-brewing-crash` (port 25575). All
passed:

- **B1 live-vs-replay parity:** 3 water bottles + 1 nether wart + 1 blaze powder, `Fuel=20`,
  `BrewTime=0`. Live: `/tick rate 1000` + `/tick step 1200t` (gameTime +1200) -> all three potions
  `minecraft:awkward`, nether wart consumed, `Fuel=19`, blaze powder still 1, `BrewTime=0`, block
  state `has_bottle_0..2=true`, `paidTicks=0`. Replay: reset to identical NBT, frozen,
  `/offline simulate 1` (1200 ticks) -> `paid=512` (400 active + 112 trailing no-ops in the last
  128-tick batch), `fastForwarded=688`, accounted exactly 1200, `handlerErrors=0`; replayed NBT
  byte-identical to live NBT and block state has all three bottles. (No blaze powder consumption
  because Fuel was already > 0.)
- **B2 quiescence:**
  - no-fuel stand (`BrewTime=0`, `Fuel=0`, water bottle + nether wart, no blaze powder):
    `/offline simulate 1` -> `paidDelta=0`, `ffDelta=1200`; state unchanged (Fuel 0, BrewTime 0,
    wart 1, potion still water).
  - blaze-only stand (`Fuel=0`, `BrewTime=0`, slot 4 blaze powder, no potion/ingredient):
    `paidDelta=128` (one 128-tick batch; the tick consumes one powder and sets Fuel 20 even with
    nothing to brew, then the rest of the batch is no-op), `ffDelta=1072`, accounted exactly 1200;
    final `Fuel=20`, blaze powder 0, `BrewTime=0`, not brewed; `handlerErrors=0`.
- **B3 crash recovery mid-replay:** mid-brew fixture `BrewTime=30000`, `Fuel=20`, 3 water bottles +
  nether wart + blaze powder; `/offline simulate 20` = 24000 ticks (never reaches BrewTime 0).
  - Control uninterrupted: `paid=24000`, `ff=0`, final `BrewTime=6000`, ingredients unchanged.
  - Crash phase: poll status and hard-kill right after a partial replay was observed
    (cycle 1: `paid` observed at 640, `BrewTime=27696`, then `save-all flush` + `Process.Kill`);
    natural downtime zeroed on each restart (`lastRealMillis` +1 h). Cycles 2/3 restart and run
    again then hard-kill; final restart lets remaining debt settle. Final: `paid=0`, `ff=0`,
    `BrewTime=5975` (25 live startup ticks before `/tick freeze` landed, legitimate live progress —
    control had 0 because the stand was placed after freeze), ingredients/potions match control,
    total progress 24025 = 24000 offline ticks + 25 live ticks. No double replay of the partially
    persisted ticks, no mod errors. Cycle 2 session paid 15936 (remaining offline ticks after the
    first partial save).
- **B4 developer log toggle:** summaries observed in server log for simulated catch-ups;
  `/offline devlog off` suppresses new summaries; `/offline devlog on` restores them;
  `/offline devlog details off` reports `(per-chunk details: off)` and summaries still emitted;
  details on restores status. No mod error lines in any run.

### 22.4 Full regression suite re-run against final jar (2026-12-16)

All passed: `test-brewing.ps1`, `test-hardening.ps1` (H1-H3), `test-parity.ps1` (6000 live vs
replay byte-identical), `test-crash.ps1` (5 hard kills, 60 ingots, drift 32), `run-smoke.ps1`
(smoke A/B/C + natural downtime restarts; server world deleted first — the existing world had
accumulated real clock downtime), `test-clock.ps1` (all 4 clock edge sessions),
`test-time-model.ps1` (all 4 sessions).

Notes/caveats added to README: brewing stand replay + safety gate + quiescence, developer log
commands/default/toggles, startup live-tick drift in crash test, and that chat per-chunk details
are capped while full detail lines are DEBUG in the server log.

## 23. Production hardening: config, schema migration, save performance, lifecycle and stress (2026-12-17)

Scope of this phase: make the downtime-only replay mod safe to ship beyond a PoC without changing the
core replay model or the handler architecture. All changes were verified against the final built JAR
`offlineprogression-0.1.0.jar` (SHA-256
`D6B2A125D22CF5404835A2B3680F0416664796B1C479E646539E4E5942200939`).

### 23.1 User configuration (`ModConfig`)

`<gameDir>/config/offlineprogression.json`, loaded at mod init and reloaded at `SERVER_STARTED`:

```json
{ "version": 1, "maxOfflineMinutes": 1440, "developerLog": true, "developerLogDetails": true }
```

- `maxOfflineMinutes` default 1440 (24 h), valid `0..525600` (0 disables offline progress). Caps
  natural start-up downtime (`SimClock.recover`), `/offline simulate`, and `SimClock.addTicks`
  (minutes x 1200, overflow-guarded). Out-of-range values clamp; non-numeric falls back to default
  with a warning.
- `developerLog` / `developerLogDetails` replace the old hard-coded defaults and persist when
  toggled with `/offline devlog [on|off]` / `/offline devlog details [on|off]`. The INFO summary is
  only logged when enabled.
- Atomic write (temp + fsync + atomic move). Missing file -> write defaults. Corrupt/unreadable JSON
  or invalid root -> error log, original copied to `offlineprogression.json.corrupt`, defaults saved.
  Older version (missing version) -> migrated and rewritten. Newer version (>1) -> error log, use
  defaults in memory, do not overwrite the file.
- New commands: `/offline config`, `/offline maxoffline [minutes]` (get/set + persist), in addition
  to the existing status/simulate/catchup/devlog commands.

### 23.2 Clock versioning and downtime cap (`SimClock`)

- `clock.json` now writes `"version": 1`.
- Legacy unversioned files with valid fields are adopted as-is and rewritten with version 1.
- Unknown version, corrupt JSON, wrong-typed fields, or out-of-range values (negative offset /
  enabledSince / lastGameTime, non-positive `lastRealMillis`, absurdly large offset) fail closed:
  error log, reset `offset = 0`, `enabledSince = gameTime`, zero catch-up, rewritten on the next
  save.
- Natural downtime capped at `config.maxOfflineTicks()`; `lastDowntimeTicks`,
  `lastRealElapsedTicks`, `lastRecoveredTicks` expose raw vs applied numbers in status/report.
- `/offline simulate` reports requested vs applied ticks when capped.

### 23.3 Ledger schema v2, migration and corruption handling (`ChunkLedger`)

- Chunk NBT root gains `offlineprogression:ledger_version` (int, `SCHEMA_VERSION = 2`).
  `offlineprogression:epoch` is written only when non-empty and the key is removed when the epoch
  becomes empty (schema 1 wrote empty lists).
- `readStamp`:
  - v2: validates all keys; any wrong type / negative value / malformed epoch entry / unknown type
    id fails closed.
  - v1 (no version key, `stamp > 0`, `offset_seen >= 0`): adopted as-is, `ledgerLegacyReads++`,
    rewritten to v2 on the next save (empty epoch list dropped).
  - missing/non-positive stamp or negative `offset_seen`: pre-install baseline, no catch-up.
  - unknown future version (>2) or corrupt v2: warn, `ledgerCorruptReads++`, baseline counters (no
    replay / no fast-forward, debt forfeited for that load) and empty epoch.
- New diagnostics: `ledgerLegacyReads`, `ledgerCorruptReads`, `ledgerDirtyMarks`.
- Fix found during testing: `SERVER_STARTED` no longer calls `DIAG.reset()`; spawn chunks deserialize
  and read their ledgers *before* `SERVER_STARTED`, so resetting there wiped `stampsRead` /
  `stampsMissing` / legacy / corruption counters. Counters now reset only at `SERVER_STOPPED`.

### 23.4 Save performance

Problem: the previous code dirtied all active/loaded chunks on every `BEFORE_SAVE`, so `/save-all`
re-serialized every loaded chunk even when nothing but the live `stamp` moved.

Design:

- `Entry.ledgerDirty` + `WorldLedger.dirty` set. `ChunkLedger.markLedgerDirty(world, e)` is called
  only when `offsetSeen` or the epoch changes (replay payment, settle, forfeit, epoch change via
  `updateEpoch` when old or new epoch is non-empty); each call also does
  `chunk.setNeedsSaving(true)` so vanilla persists the chunk on unload/background auto-save.
- Stamp-only movement (live ticks, `onChunkLoad` settle, drain with `owed <= 0`, baseline in
  `onChunkLoad`/drain) does not dirty or schedule a save. `offsetSeen` — not `stamp` — drives debt,
  so a stale persisted stamp is harmless.
- `markDirtyLedgers(server)` replaces `markActiveDirty` at `BEFORE_SAVE` and `SERVER_STOPPING`: it
  marks only entries in `dirty` whose chunk is currently loaded (`ledgerDirtyMarks++`), and drops
  the flag for entries whose chunk is unloaded (that chunk was already marked dirty at mutation
  time and saved on unload).
- `writeStamp` writes all ledger keys on every serialization (including fresh chunk generation),
  increments `stampsWritten`, clears `ledgerDirty` and removes the entry from `dirty`.
- `updateEpoch` treats null/empty -> empty as non-persisted (no dirty).

Vanilla facts verified with `javap` on 1.21.1 (`ServerChunkLoadingManager`):

- `unloadChunks(BooleanSupplier)` runs every tick and background-saves up to 20 dirty chunks per
  tick via `save(ChunkHolder)`, with a per-chunk 10 s throttle (`chunkToNextSaveTimeMs`).
- `/save-all flush` bypasses the throttle and force-saves remaining dirty chunks.
- Therefore `needsSaving` ledger chunks are persisted by vanilla's background saver long before
  `BEFORE_SAVE`; `ledgerDirtyMarks` counts only explicit pre-save marks, while `stampsWritten`
  counts every serialization.
- Fresh-world startup always serializes loaded chunks (generation), so `stampsWritten=49` on the
  first flush is expected, not a ledger-dirtying regression.

Also verified vanilla fuel behavior (`BlastFurnaceBlockEntity#getFuelTime`,
`SmokerBlockEntity#getFuelTime` return `super.getFuelTime(stack) / 2`): coal burns 800 ticks in
blast furnace/smoker, not 1600. The stress expectations were corrected to 1 coal remaining after 64
smelts (8 of 9 used); the mod replay was already correct.

### 23.5 World lifecycle

`test-lifecycle.ps1` (dedicated server, 6 sessions, 93 assertions):

- L1 create world, `/offline simulate 1`, flush, clean stop (exit 0): paid 1200, 6 ingots, clock
  v1 / offset 1200, config defaults written, no ERROR/FATAL/Exception lines.
- L2 reopen with zero downtime: 81 stamps read, 0 paid/ff/forfeit, offset 1200, persisted furnace
  state and `RecipesUsed` intact, clean exit.
- L3 60 s natural downtime (real-time gap): downtime 1676, paid exactly 1676 on the active chunk
  (0 fast-forward), 24 empty chunks forfeited 40224, offset 2876, ingots 6 -> 14, clean exit.
- L4-L6 three further zero-downtime restarts: 0 paid/ff/forfeit, 0 dirty marks, no legacy/corrupt
  reads, offset 2876 persisted, chunk `ledger_version=2`, `offset_seen == 2876`, epoch preserved,
  exit 0 and no mod error lines each time.

`SERVER_STOPPED` static-state audit: `CLOCK.clear()`, `LEDGER.clear()`, `CATCHUP.clear()`,
`REPORT.onServerStopped()`, `DIAG.reset()`. Boundary: in-client "Save and Quit to Title" (integrated
server in the client JVM) could not be automated headlessly; dedicated start/stop cycles exercise
the same save/stop/reopen code paths and the cleanup path is audited, not runtime-tested in-client.

### 23.6 Stress test (`test-stress.ps1`, 863 assertions)

Setup: 9 forceloaded machine chunks in a 3x3 grid spaced 4 chunks apart (97 loaded chunks total,
`active=182` includes neighbour/ring chunks), 7 machines per chunk = 63 machines: furnace, blast
furnace and smoker (64 raw input + 9 coal each), a small furnace (1+1), a quiescent no-fuel
furnace, an active brewing stand, and a quiescent no-fuel stand. Note: headless worlds without a
player need `forceload add -16 -16 16 16` for deterministic block-ticking; bulk `data merge`
batches must be drained from stdout concurrently (189 commands overflow the pipe buffer).

- S1 `/offline simulate 1440` (24 h = 1,728,000 ticks, default cap not hit): command-to-settled
  ~4.08 s wall (`drainMsTotal ≈ 274 ms`, worst drain 62.9 ms); paid 116,352 (9 x 12,928),
  fast-forwarded 15,435,648 (9 x 1,715,072), forfeited 152,064,000 (88 empty chunks x 1,728,000),
  `handlerErrors=0`; all 63 machines exact (64 ingots/cooked items; furnace 1 coal left; blast
  furnace/smoker 1 coal left at 800-tick coal; small furnace 1 ingot; brewing stand 3 awkward
  potions with Fuel 19 and 1 blaze powder; quiescent machines untouched); chunk(0,0) NBT schema 2,
  `offset_seen=1728000`, epoch has all 7 block entities incl. furnace/blast_furnace/smoker/
  brewing_stand.
- S2 restart zero downtime: 0 paid/ff/forfeit, 0 dirty marks, 21 sampled machines intact; second
  24 h simulate with all machines quiescent: paid 0, fast-forwarded 15,552,000 (9 x 24 h), all 63
  machines unchanged, offset 3,456,000.
- S3 another restart: 0 paid/ff/forfeit, 0 dirty marks, no legacy/corrupt reads, offset 3,456,000,
  21 sampled machines intact, clean exits, no mod error lines.

### 23.7 Other production tests

- `test-config.ps1` (62 assertions): defaults, `/offline config`, devlog/details persistence across
  restart, suppressed summaries, corrupt config -> `.corrupt` backup + defaults, future version
  preserved on disk, `maxoffline 5` caps both `/offline simulate 10` (6000 ticks with notice) and a
  2 h natural downtime (raw 144,524 -> 6,000), `maxoffline 0` disables both, out-of-range rejected.
- `test-saveperf.ps1` (38 assertions): see 23.4; furnace placed at interior underground site
  `5 -63 5` (chunk (0,0), no cross-chunk neighbour dirtying); fresh startup dirty marks 0, flush 1
  writes 49 stamps, flush 2 writes 0/0, live ticks add 0 marks, simulate 1 writes exactly 25
  settled chunks (1 furnace + 24 empty) and 0 extra dirty marks for the other 24 chunks, flush
  after the 10 s throttle writes 0/0, zero-downtime restart reads 81 stamps with 0 paid/ff/forfeit
  and 0 dirty marks, post-restart flush writes 0 stamps.
- `test-schema.ps1` (83 assertions) using the preserved legacy JAR world: schema-1 adoption with
  `ledgerLegacyReads=81` and no catch-up, rewrite to schema 2 with empty epoch key removed; future
  ledger version 999, wrong-typed `stamp`, malformed epoch entry (missing `type`), and future clock
  version 999 all fail closed with the expected counters/warnings and recover on the next valid
  save/catch-up.

### 23.8 Full regression against the final JAR (2026-12-17)

All passed: `run-smoke.ps1` (42, fresh world/config), `test-brewing.ps1` (51),
`test-hardening.ps1` (76), `test-parity.ps1` (10), `test-crash.ps1` (21, 60 ingots, 4 raw iron,
`BurnTime=760`, `CookTime=41`, drift 41), `test-clock.ps1` (24), `test-time-model.ps1` (87).
Every suite deletes `<serverDir>\config\offlineprogression.json` (+ `.corrupt`) before running so
persisted config from another test cannot leak.

### 23.9 Remaining limitations (production hardening)

- Still singleplayer/single-server first; no cross-server locking, no compatibility claims for
  untested mods, no Create/AE2, no entity/mob/redstone/hoppers replay.
- Downtime-only model: online-unloaded chunks never progress; only `maxOfflineMinutes` is
  configurable.
- A chunk with no eligible block entity forfeits its debt, so a machine placed into such a chunk
  after downtime is added gets no retroactive credit (epoch-based by design).
- Epoch identity is `(pos, type)`; same-type replacement or item insertion during the catch-up
  window is not detected.
- Stamp-only updates are persisted lazily; `offsetSeen`/epoch changes are persisted eagerly via
  `setNeedsSaving`, with vanilla's 10 s background-save throttle applying to normal autosaves (a
  crash within that window simply leaves the remaining debt to be paid on the next start).
- In-client exit-to-title lifecycle was not automated headlessly (dedicated-server cycles + static
  cleanup audit only).
- No per-world config override and no in-game config UI (commands only).
