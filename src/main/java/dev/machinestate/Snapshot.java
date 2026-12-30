package dev.machinestate;

import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.*;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.*;
import net.minecraft.world.entity.projectile.FishingHook;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.*;
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.ticks.*;
import java.util.*;

/** End-of-server-tick, one fully ticking region. Schema 2 uses stable block palette & registry IDs (cross-restart safe). */
record Snapshot(Region area, CompoundTag data) {
    static final int SCHEMA = 2;
    static final int QUIET = Block.UPDATE_SKIP_ALL_SIDEEFFECTS | Block.UPDATE_CLIENTS;

    static Snapshot capture(ServerLevel w, Region area) throws Exception {
        if (!w.getServer().isSameThread()) throw new IllegalStateException("Wrong thread");
        var chunks = area.loaded(w);
        CompoundTag n = new CompoundTag();
        n.putString("dimension", w.dimension().identifier().toString());
        n.putLong("lo", area.lo().asLong());
        n.putLong("hi", area.hi().asLong());

        // Stable block-state palette + index array (deterministic encounter order, cross-restart safe).
        int[] blocks = new int[area.volume()];
        Reference2IntOpenHashMap<BlockState> stateToIdx = new Reference2IntOpenHashMap<>();
        stateToIdx.defaultReturnValue(-1);
        ListTag palette = new ListTag();
        int i = 0;
        for (var p : area.positions()) {
            BlockState state = w.getBlockState(p);
            int idx = stateToIdx.getInt(state);
            if (idx < 0) {
                idx = palette.size();
                stateToIdx.put(state, idx);
                palette.add(NbtUtils.writeBlockState(state));
            }
            blocks[i++] = idx;
        }
        n.put("palette", palette);
        n.putIntArray("blocks", blocks);

        var bes = new ListTag();
        // Registration order matters for pistons. Save non-tickers afterwards.
        Set<BlockPos> positions = new LinkedHashSet<>();
        for (var ticker : w.blockEntityTickers) {
            BlockPos tp = ticker.getPos();
            if (tp != null && !ticker.isRemoved() && area.contains(tp)) positions.add(tp);
        }
        var other = new TreeSet<BlockPos>();
        List<ScheduledTick<Block>> bt = new ArrayList<>();
        List<ScheduledTick<Fluid>> ft = new ArrayList<>();
        for (LevelChunk c : chunks) {
            c.getBlockEntitiesPos().stream().filter(area::contains).forEach(other::add);
            allTicks(w, (LevelChunkTicks<Block>) c.getBlockTicks()).filter(t -> area.contains(t.pos())).forEach(bt::add);
            allTicks(w, (LevelChunkTicks<Fluid>) c.getFluidTicks()).filter(t -> area.contains(t.pos())).forEach(ft::add);
        }
        positions.addAll(other);
        for (var p : positions) {
            BlockEntity be = w.getBlockEntity(p);
            if (be == null) continue;
            CompoundTag t = new CompoundTag();
            t.putLong("pos", p.asLong());
            t.put("nbt", be.saveWithFullMetadata(w.registryAccess()));
            if (be instanceof PistonMovingBlockEntity piston) {
                t.putFloat("progress", piston.progress);
                t.putFloat("previous", piston.progressO);
                t.putLong("last", piston.lastTicked - w.getGameTime());
                t.putInt("death", piston.deathTicks);
            }
            bes.add(t);
        }
        n.put("be", bes);
        n.put("bt", ticks(w, bt, BuiltInRegistries.BLOCK));
        n.put("ft", ticks(w, ft, BuiltInRegistries.FLUID));

        var events = new ListTag();
        for (var e : w.blockEvents) if (area.contains(e.pos())) {
            CompoundTag t = new CompoundTag();
            t.putLong("pos", e.pos().asLong());
            t.putString("block", BuiltInRegistries.BLOCK.getKey(e.block()).toString());
            t.putInt("a", e.paramA());
            t.putInt("b", e.paramB());
            events.add(t);
        }
        n.put("events", events);

        var entities = new ListTag();
        var bots = new ListTag();
        for (Entity e : w.getAllEntities()) {
            if (!area.contains(e.blockPosition()) || e.isRemoved()) continue;
            if (e instanceof ServerPlayer player) {
                if (CarpetState.isNonShadowFake(player)) {
                    bots.add(CarpetState.capture(player));
                }
                // Skip real players and shadow players so operators can stand/fly inside the selection while backing up.
                continue;
            }
            if (e.isPassenger()) continue;
            if (involvesRealPlayer(e)) continue;
            var out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, w.registryAccess());
            if (!e.save(out)) continue;
            var tag = out.buildResult();
            tag.putInt("msAge", e.tickCount);
            entities.add(tag);
        }
        n.put("entities", entities);
        n.put("bots", bots);
        return new Snapshot(area, n);
    }

    // A FULL border chunk may never have reached BLOCK_TICKING. Its saved ticks are
    // not yet in getAll(). Read them without advancing their clocks during backup.
    static <T> java.util.stream.Stream<ScheduledTick<T>> allTicks(ServerLevel w, LevelChunkTicks<T> ticks) {
        var pending = ticks.pendingTicks;
        if (pending == null || pending.isEmpty()) return ticks.getAll();
        var saved = java.util.stream.IntStream.range(0, pending.size())
                .mapToObj(i -> pending.get(i).unpack(w.getGameTime(), (long) i - pending.size()));
        return java.util.stream.Stream.concat(saved, ticks.getAll());
    }

    private <T> void clearPending(LevelChunkTicks<T> ticks) {
        if (ticks.pendingTicks == null || ticks.pendingTicks.isEmpty()) return;
        var keep = new ArrayList<SavedTick<T>>();
        for (var saved : ticks.pendingTicks) {
            if (area.contains(saved.pos())) ticks.ticksPerPosition.remove(ScheduledTick.probe(saved.type(), saved.pos()));
            else keep.add(saved);
        }
        ticks.pendingTicks = keep;
    }

    private static <T> ListTag ticks(ServerLevel w, List<ScheduledTick<T>> list, Registry<T> registry) {
        list.sort(Comparator.comparingLong(ScheduledTick::subTickOrder));
        ListTag tags = new ListTag();
        for (var tick : list) {
            var n = new CompoundTag();
            n.putLong("pos", tick.pos().asLong());
            n.putString("id", Objects.toString(registry.getKey(tick.type()), ""));
            n.putLong("delay", tick.triggerTick() - w.getGameTime());
            n.putInt("priority", tick.priority().ordinal());
            tags.add(n);
        }
        return tags;
    }

    List<CompoundTag> list(String key) { return data.getList(key).orElseThrow().compoundStream().toList(); }
    static BlockPos pos(CompoundTag tag) { return BlockPos.of(tag.getLong("pos").orElseThrow()); }
    static int num(CompoundTag tag, String name) { return tag.getInt(name).orElseThrow(); }

    private <T> void schedule(ServerLevel w, String key, LevelTicks<T> ticks, Registry<T> registry) {
        ticks.clearArea(area.box());
        for (var t : list(key)) {
            T type;
            var strId = t.getString("id");
            if (strId.isPresent() && !strId.get().isEmpty()) {
                type = Objects.requireNonNull(registry.getValue(Identifier.parse(strId.get())), "Unknown tick type: " + strId.get());
            } else {
                type = Objects.requireNonNull(registry.byId(num(t, "id")));
            }
            ticks.schedule(new ScheduledTick<>(type,
                    pos(t), w.getGameTime() + t.getLong("delay").orElseThrow(),
                    TickPriority.values()[num(t, "priority")], w.nextSubTickCount()));
        }
    }

    // Preflight checks happen before discarding any live entity.
    void check(ServerLevel w, Snapshot current) {
        String snapDim = Archive.cleanDim(data.getStringOr("dimension", ""));
        String curDim = Archive.cleanDim(current.data.getStringOr("dimension", ""));
        if (!area.equals(current.area) || !snapDim.equals(curDim))
            throw new IllegalStateException("World or region changed");
        if (data.getIntArray("blocks").orElseThrow().length != area.volume()) throw new IllegalStateException("Invalid volume");
        // Verify saved bots do not conflict with online real players or TIS rule mismatch.
        var playerList = w.getServer().getPlayerList();
        boolean curRealTicks = false;
        try { curRealTicks = CarpetState.realTicks(); } catch (ReflectiveOperationException ignored) {}
        for (var t : list("bots")) {
            if (t.getBooleanOr("realTicks", false) != curRealTicks) {
                throw new IllegalStateException("Carpet TIS fakePlayerTicksLikeRealPlayer rule changed");
            }
            UUID botUuid = UUID.fromString(t.getString("uuid").orElseThrow());
            ServerPlayer byUuid = playerList.getPlayer(botUuid);
            if (byUuid != null && !CarpetState.isNonShadowFake(byUuid)) {
                throw new IllegalStateException("Saved bot UUID belongs to a real/shadow player: " + byUuid.getName().getString());
            }
            String botName = t.getStringOr("name", "");
            if (byUuid == null && !botName.isEmpty()) {
                ServerPlayer byName = playerList.getPlayerByName(botName);
                if (byName != null && !CarpetState.isNonShadowFake(byName)) {
                    throw new IllegalStateException("真人玩家与备份假人重名: " + botName);
                }
            }
        }
        for (var e : entities(w)) {
            if (!area.contains(e.blockPosition())) {
                throw new IllegalStateException("Saved entity outside area: " + e.getUUID());
            }
            for (var part : e.getSelfAndPassengers().toList()) {
                Entity live = w.getEntityInAnyDimension(part.getUUID());
                if (live != null && (live instanceof ServerPlayer || involvesRealPlayer(live.getRootVehicle()))) {
                    throw new IllegalStateException("Entity conflicts with real player: " + part.getUUID());
                }
            }
        }
    }

    private List<Entity> entities(ServerLevel w) {
        List<Entity> result = new ArrayList<>();
        for (var n : list("entities")) {
            var e = Objects.requireNonNull(EntityType.loadEntityRecursive(n.copy(), w, EntitySpawnReason.LOAD, EntityProcessor.NOP));
            e.tickCount = num(n, "msAge");
            result.add(e);
        }
        return result;
    }

    static boolean involvesRealPlayer(Entity root) {
        if (root instanceof ServerPlayer sp && !CarpetState.isNonShadowFake(sp)) {
            return true;
        }
        for (Entity p : root.getIndirectPassengers()) {
            if (p instanceof ServerPlayer sp && !CarpetState.isNonShadowFake(sp)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Removes an entity from its level without triggering destruction side effects such as
     * container item drops (hopper/chest minecarts, chest boats), leash drops, slime splitting,
     * or on-death mob effects.
     */
    static void discardQuietly(Entity e) {
        if (e.isRemoved()) return;
        if (e instanceof Leashable leashable && leashable.isLeashed()) {
            leashable.removeLeash();
        }
        if (e instanceof LivingEntity living) {
            living.getBrain().clearMemories();
        }
        if (e instanceof FishingHook) {
            e.remove(Entity.RemovalReason.DISCARDED);
            return;
        }
        e.setRemoved(Entity.RemovalReason.DISCARDED);
    }

    private static boolean hasServerTicker(ServerLevel w, BlockState state, BlockEntity be) {
        return state.getTicker(w, be.getType()) != null;
    }

    void install(ServerLevel w) throws Exception {
        var chunks = area.loaded(w);
        var incoming = entities(w);
        List<Entity> discard = new ArrayList<>();
        for (var e : w.getAllEntities()) {
            if (e instanceof ServerPlayer || e.isRemoved()) continue;
            Entity root = e.getRootVehicle();
            if (involvesRealPlayer(root)) continue;
            if (area.contains(root.blockPosition())) {
                discard.add(e);
            }
        }
        discard.forEach(Snapshot::discardQuietly);

        var states = data.getIntArray("blocks").orElseThrow();
        var paletteOpt = data.getList("palette");
        List<BlockState> pal = null;
        if (paletteOpt.isPresent()) {
            var blockLookup = w.registryAccess().lookupOrThrow(Registries.BLOCK);
            pal = paletteOpt.get().compoundStream()
                    .map(tag -> NbtUtils.readBlockState(blockLookup, tag))
                    .toList();
        }

        // Preserve unchanged non-ticking block entities (e.g., chests, barrels, droppers) to avoid
        // churning hundreds of container BEs / client sync packets and Lithium inventory caches.
        var beTags = list("be");
        Map<BlockPos, CompoundTag> targetBeNbt = new HashMap<>(beTags.size() * 2);
        for (var t : beTags) {
            targetBeNbt.put(pos(t), t.getCompound("nbt").orElseThrow());
        }
        Set<BlockPos> tickingBe = new HashSet<>();
        for (var ticker : w.blockEntityTickers) {
            BlockPos tp = ticker.getPos();
            if (tp != null && !ticker.isRemoved() && area.contains(tp)) tickingBe.add(tp);
        }
        Set<BlockPos> preservedBe = new HashSet<>();
        for (var c : chunks) {
            for (var p : c.getBlockEntitiesPos()) {
                if (!area.contains(p)) continue;
                BlockEntity liveBe = w.getBlockEntity(p);
                CompoundTag targetNbt = targetBeNbt.get(p);
                BlockState liveState = w.getBlockState(p);
                int rawId = states[area.indexOf(p)];
                BlockState targetState = pal != null ? pal.get(rawId) : Block.stateById(rawId);
                if (liveBe != null && targetNbt != null && liveState == targetState
                        && !(liveBe instanceof PistonMovingBlockEntity)
                        && !tickingBe.contains(p)
                        && !hasServerTicker(w, liveState, liveBe)
                        && targetNbt.equals(liveBe.saveWithFullMetadata(w.registryAccess()))) {
                    preservedBe.add(p);
                } else {
                    w.removeBlockEntity(p);
                }
            }
        }

        List<BlockPos> changedChests = new ArrayList<>();
        if (pal != null) {
            int i = 0;
            for (var cursor : area.positions()) {
                BlockState state = pal.get(states[i++]);
                BlockState current = w.getBlockState(cursor);
                if (current != state) {
                    BlockPos imm = cursor.immutable();
                    w.setBlock(imm, state, QUIET);
                    if (state.getBlock() instanceof ChestBlock || current.getBlock() instanceof ChestBlock) {
                        changedChests.add(imm);
                    }
                }
            }
        } else {
            // Backward compatibility for in-session schema=1 snapshots.
            int i = 0;
            for (var cursor : area.positions()) {
                var state = Block.stateById(states[i++]);
                BlockState current = w.getBlockState(cursor);
                if (current != state) {
                    BlockPos imm = cursor.immutable();
                    w.setBlock(imm, state, QUIET);
                    if (state.getBlock() instanceof ChestBlock || current.getBlock() instanceof ChestBlock) {
                        changedChests.add(imm);
                    }
                }
            }
        }

        // setBlock may have created default block entities. Re-register non-preserved BEs in snapshot order.
        for (var t : beTags) {
            BlockPos p = pos(t);
            if (!preservedBe.contains(p)) w.removeBlockEntity(p);
        }
        for (var t : beTags) {
            BlockPos p = pos(t);
            if (preservedBe.contains(p)) continue;
            BlockState st = w.getBlockState(p);
            CompoundTag beNbt = t.getCompound("nbt").orElseThrow();
            var be = Objects.requireNonNull(BlockEntity.loadStatic(p, st, beNbt.copy(), w.registryAccess()));
            w.setBlockEntity(be);
            if (be instanceof PistonMovingBlockEntity piston) {
                piston.progress = t.getFloat("progress").orElseThrow();
                piston.progressO = t.getFloat("previous").orElseThrow();
                piston.lastTicked = w.getGameTime() + t.getLong("last").orElseThrow();
                piston.deathTicks = num(t, "death");
            } else if (be instanceof BeaconBlockEntity beacon) {
                // BeaconBlockEntity.saveAdditional writes "Levels" but loadAdditional ignores it.
                beacon.levels = beNbt.getIntOr("Levels", 0);
            }
            w.getChunkSource().blockChanged(p);
            if (st.getBlock() instanceof ChestBlock) changedChests.add(p);
        }
        // Ensure both halves of any restored/updated double chest sync to clients together.
        for (BlockPos p : changedChests) {
            BlockState st = w.getBlockState(p);
            if (st.getBlock() instanceof ChestBlock && st.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
                BlockPos partner = p.relative(ChestBlock.getConnectedDirection(st));
                w.getChunkSource().blockChanged(partner);
            }
        }
        // clearArea only sees unpacked ticks. Leave pending ticks outside the selection untouched.
        for (var c : chunks) {
            clearPending((LevelChunkTicks<Block>) c.getBlockTicks());
            clearPending((LevelChunkTicks<Fluid>) c.getFluidTicks());
        }
        schedule(w, "bt", w.getBlockTicks(), BuiltInRegistries.BLOCK);
        schedule(w, "ft", w.getFluidTicks(), BuiltInRegistries.FLUID);
        w.clearBlockEvents(area.box());
        for (var t : list("events")) {
            Block block;
            var blockKey = t.getString("block");
            if (blockKey.isPresent() && !blockKey.get().isEmpty()) {
                block = Objects.requireNonNull(BuiltInRegistries.BLOCK.getValue(Identifier.parse(blockKey.get())));
            } else {
                block = BuiltInRegistries.BLOCK.byId(num(t, "block"));
            }
            w.blockEvent(pos(t), block, num(t, "a"), num(t, "b"));
        }
        // Quietly remove any live copies of saved entities (or passengers) that moved outside area
        // or into another dimension before re-spawning them at their saved state inside area.
        for (var e : incoming) {
            for (var part : e.getSelfAndPassengers().toList()) {
                Entity dup = w.getEntityInAnyDimension(part.getUUID());
                if (dup != null && !dup.isRemoved()) {
                    if (dup instanceof ServerPlayer || involvesRealPlayer(dup.getRootVehicle())) {
                        throw new IllegalStateException("Entity conflicts with real player: " + part.getUUID());
                    }
                    ServerLevel dupLevel = dup.level() instanceof ServerLevel sl ? sl : null;
                    BlockPos dupPos = dup.blockPosition();
                    discardQuietly(dup);
                    if (dupLevel != null) {
                        var dupChunk = dupLevel.getChunkSource().getChunkNow(dupPos.getX() >> 4, dupPos.getZ() >> 4);
                        if (dupChunk != null) dupChunk.markUnsaved();
                    }
                }
            }
        }
        for (var e : incoming) {
            if (e.isVehicle()) {
                for (var part : e.getSelfAndPassengers().toList()) {
                    if (!w.addFreshEntity(part)) throw new IllegalStateException("Cannot add " + part);
                }
            } else if (!w.addFreshEntity(e)) {
                throw new IllegalStateException("Cannot add " + e);
            }
        }
        for (var t : list("bots")) CarpetState.restore(w, t);
        // LevelChunk.setBlockEntity does not call markUnsaved(); ensure BE/tick/entity-only restores persist to disk.
        for (var c : chunks) c.markUnsaved();
    }
}
