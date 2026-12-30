package dev.machinestate;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.*;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityProcessor;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BeaconBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;
import net.minecraft.world.ticks.TickPriority;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.security.DigestInputStream;
import java.util.zip.GZIPInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

/** Incremental full-chunk snapshots. Undo uses an independent blob pool and exact target sets. */
final class GlobalArchive {
    private record ChunkKey(String dimension, int x, int z) {}

    private record Meta(String name, long createdAt, long sizeBytes, long tick,
                        int activeChunks, int totalChunks, int newBlobs, int reusedBlobs,
                        List<String> dimensions) {}

    private final Path root;
    private final Path blobsDir;
    private final Path manifestsDir;
    private final Map<String, Meta> metas = new LinkedHashMap<>();
    final GlobalArchive undo;
    private Map<ChunkKey, String> lastManifest = new LinkedHashMap<>();
    private String lastManifestName = "";

    GlobalArchive(Path base) {
        this(base, new GlobalArchive(base.resolve("undo"), null));
    }

    GlobalArchive(Path base, GlobalArchive protection) {
        undo = protection == null ? this : protection;
        this.root = base.resolve("global");
        this.blobsDir = root.resolve("blobs");
        this.manifestsDir = root.resolve("manifests");
        loadExistingManifests();
        writeCatalogQuietly();
    }

    private void loadExistingManifests() {
        metas.clear();
        lastManifest = new LinkedHashMap<>();
        lastManifestName = "";
        if (!Files.isDirectory(manifestsDir)) return;
        try (var stream = Files.list(manifestsDir)) {
            List<Path> files = stream
                    .filter(p -> p.getFileName().toString().endsWith(".nbt.gz"))
                    .toList();
            List<Map.Entry<Meta, CompoundTag>> loaded = new ArrayList<>();
            for (Path p : files) {
                try {
                    CompoundTag tag = NbtIo.readCompressed(p, NbtAccounter.create(128L << 20));
                    String fn = p.getFileName().toString();
                    String name = tag.getStringOr("name", fn.substring(0, fn.length() - ".nbt.gz".length()));
                    long ts = tag.getLongOr("timestamp", Files.getLastModifiedTime(p).toMillis());
                    long written = tag.getLongOr("writtenBytes", 0L) + Files.size(p);
                    long tick = tag.getLongOr("tick", 0L);
                    int active = tag.getIntOr("activeChunks", 0);
                    int newB = tag.getIntOr("newBlobs", 0);
                    int reusedB = tag.getIntOr("reusedBlobs", 0);
                    List<CompoundTag> chunks = tag.getListOrEmpty("chunks").compoundStream().toList();
                    Set<String> dims = new LinkedHashSet<>();
                    for (CompoundTag c : chunks) {
                        String d = c.getStringOr("dim", "");
                        if (!d.isEmpty()) dims.add(d);
                    }
                    Meta meta = new Meta(name, ts, written, tick, active, chunks.size(), newB, reusedB, new ArrayList<>(dims));
                    loaded.add(Map.entry(meta, tag));
                } catch (Exception ex) {
                    MachineState.LOG.warn("Skipping unreadable global manifest {}", p, ex);
                }
            }
            loaded.sort(Comparator.comparingLong(e -> e.getKey().createdAt));
            for (var e : loaded) {
                metas.put(e.getKey().name, e.getKey());
            }
            if (!loaded.isEmpty()) {
                var latest = loaded.getLast();
                lastManifestName = latest.getKey().name;
                Map<ChunkKey, String> restored = new LinkedHashMap<>();
                for (CompoundTag entry : latest.getValue().getListOrEmpty("chunks").compoundStream().toList()) {
                    String dim = entry.getStringOr("dim", "");
                    int cx = entry.getIntOr("x", 0);
                    int cz = entry.getIntOr("z", 0);
                    String hash = entry.getStringOr("hash", "");
                    if (!dim.isEmpty() && !hash.isEmpty()) {
                        restored.put(new ChunkKey(dim, cx, cz), hash);
                    }
                }
                lastManifest = restored;
            }
        } catch (IOException e) {
            MachineState.LOG.warn("Failed to scan existing global manifests", e);
        }
    }

    Set<String> names() {
        return Collections.unmodifiableSet(metas.keySet());
    }

    // FULL includes non-ticking borders. Do not request or generate chunks while enumerating.
    static List<Map.Entry<ServerLevel, LevelChunk>> loadedTargets(MinecraftServer server) {
        List<Map.Entry<ServerLevel, LevelChunk>> targets = new ArrayList<>();
        for (ServerLevel w : server.getAllLevels()) {
            for (var holder : w.getChunkSource().chunkMap.visibleChunkMap.values()) {
                var ready = holder.getFullChunkFuture().getNow(null);
                LevelChunk chunk = ready == null ? null : ready.orElse(null);
                if (chunk != null && w.areEntitiesLoaded(chunk.getPos().toLong())) targets.add(Map.entry(w, chunk));
            }
        }
        return targets;
    }

    String backup(MinecraftServer server, String name) throws Exception {
        if (!server.isSameThread()) throw new IllegalStateException("Wrong thread");
        var targets = loadedTargets(server);
        if (targets.isEmpty()) return "skipped global backup " + name + " (无已加载区块)";
        return write(server, name, targets);
    }

    private String write(MinecraftServer server, String name, List<Map.Entry<ServerLevel, LevelChunk>> targets) throws Exception {
        if (!name.matches("[a-zA-Z0-9_-]{1,48}") || metas.containsKey(name)
                || Files.exists(manifestsDir.resolve(name + ".nbt.gz"))) {
            throw new IllegalArgumentException("无效或重复的全局备份名: " + name);
        }
        long start = System.nanoTime();
        awaitEntities(targets);
        Files.createDirectories(blobsDir);
        Files.createDirectories(manifestsDir);

        Map<ChunkKey, String> nextManifest = undo == this ? new LinkedHashMap<>() : new LinkedHashMap<>(lastManifest);
        int newBlobs = 0;
        int reusedBlobs = 0;
        long writtenBytes = 0;

        for (var target : targets) {
            ServerLevel w = target.getKey();
            LevelChunk chunk = target.getValue();
            ChunkPos cp = chunk.getPos();
            String dimId = w.dimension().identifier().toString();

            CompoundTag blobTag = captureChunkBlob(w, chunk, dimId);
            String hash = sha256Hex(serializeUncompressed(blobTag));

            Path shardDir = blobsDir.resolve(hash.substring(0, 2));
            Path blobFile = shardDir.resolve(hash + ".nbt.gz");
            if (Files.isRegularFile(blobFile)) {
                reusedBlobs++;
            } else {
                Files.createDirectories(shardDir);
                Path tmp = Files.createTempFile(shardDir, "blob-", ".tmp");
                try {
                    NbtIo.writeCompressed(blobTag, tmp);
                    long size = Files.size(tmp);
                    try {
                        Files.move(tmp, blobFile, StandardCopyOption.ATOMIC_MOVE);
                        writtenBytes += size;
                        newBlobs++;
                    } catch (FileAlreadyExistsException raced) {
                        reusedBlobs++;
                    }
                } finally {
                    Files.deleteIfExists(tmp);
                }
            }
            nextManifest.put(new ChunkKey(dimId, cp.x, cp.z), hash);
        }

        long gameTick = server.overworld().getGameTime();
        long now = System.currentTimeMillis();

        CompoundTag manifest = new CompoundTag();
        manifest.putInt("schema", 1);
        manifest.putString("type", "global_incremental");
        manifest.putString("name", name);
        manifest.putLong("tick", gameTick);
        manifest.putLong("timestamp", now);
        if (undo != this && !lastManifestName.isEmpty()) {
            manifest.putString("parent", lastManifestName);
        }
        manifest.putInt("activeChunks", targets.size());
        manifest.putInt("newBlobs", newBlobs);
        manifest.putInt("reusedBlobs", reusedBlobs);
        manifest.putLong("writtenBytes", writtenBytes);

        Set<String> dims = new LinkedHashSet<>();
        ListTag chunkList = new ListTag();
        for (var e : nextManifest.entrySet()) {
            dims.add(e.getKey().dimension());
            CompoundTag row = new CompoundTag();
            row.putString("dim", e.getKey().dimension());
            row.putInt("x", e.getKey().x());
            row.putInt("z", e.getKey().z());
            row.putString("hash", e.getValue());
            chunkList.add(row);
        }
        manifest.put("chunks", chunkList);

        Path manifestFile = manifestsDir.resolve(name + ".nbt.gz");
        Path tmpManifest = Files.createTempFile(manifestsDir, "manifest-", ".tmp");
        long manifestSize;
        try {
            NbtIo.writeCompressed(manifest, tmpManifest);
            manifestSize = Files.size(tmpManifest);
            Files.move(tmpManifest, manifestFile, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmpManifest);
        }

        Meta meta = new Meta(name, now, writtenBytes + manifestSize, gameTick,
                targets.size(), nextManifest.size(), newBlobs, reusedBlobs, new ArrayList<>(dims));
        metas.put(name, meta);
        lastManifest = nextManifest;
        lastManifestName = name;
        writeCatalogQuietly();

        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
        long kb = (writtenBytes + 1023L) / 1024L;
        return "global saved " + name
                + " tick=" + gameTick
                + " active=" + targets.size()
                + " new=" + newBlobs
                + " reused=" + reusedBlobs
                + " total=" + nextManifest.size()
                + " +" + kb + "KB"
                + " ms=" + elapsedMs;
    }

    private static void awaitEntities(List<Map.Entry<ServerLevel, LevelChunk>> targets) throws IOException {
        // FULL and entity data arrive separately. Drain completed reads without advancing game time.
        long deadline = System.nanoTime() + 5_000_000_000L;
        for (var target : targets) {
            var w = target.getKey();
            var cp = target.getValue().getPos();
            while (!w.areEntitiesLoaded(cp.toLong())) {
                w.entityManager.processPendingLoads();
                if (w.areEntitiesLoaded(cp.toLong())) break;
                if (System.nanoTime() >= deadline)
                    throw new IOException("区块实体尚未就绪，请稍后重试: " + w.dimension().identifier() + cp);
                if (!w.getChunkSource().pollTask()) java.util.concurrent.locks.LockSupport.parkNanos(500_000L);
            }
        }
    }

    private record Target(ServerLevel level, int x, int z, String hash) {}

    private CompoundTag readVerified(Target target) throws Exception {
        String hash = target.hash();
        Path path = blobsDir.resolve(hash.substring(0, 2)).resolve(hash + ".nbt.gz");
        // Hash the original uncompressed bytes, preserving the writer's NBT key order.
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (var in = new DataInputStream(new BufferedInputStream(new DigestInputStream(
                new GZIPInputStream(Files.newInputStream(path)), digest)))) {
            var tag = NbtIo.read(in, NbtAccounter.create(64L << 20));
            if (in.read() != -1 || !HexFormat.of().formatHex(digest.digest()).equals(hash)
                    || !target.level().dimension().identifier().toString().equals(tag.getStringOr("dim", ""))
                    || tag.getInt("cx").orElseThrow() != target.x() || tag.getInt("cz").orElseThrow() != target.z()
                    || tag.getCompound("chunk").isEmpty() || tag.getCompound("runtime").isEmpty())
                throw new IOException("区块校验失败: " + hash);
            return tag;
        }
    }

    private List<Target> preflight(MinecraftServer server, String name) throws Exception {
        if (!metas.containsKey(name) || !name.matches("[a-zA-Z0-9_-]{1,48}"))
            throw new IOException("全局备份不存在: " + name);
        var manifest = NbtIo.readCompressed(manifestsDir.resolve(name + ".nbt.gz"), NbtAccounter.create(128L << 20));
        var entries = manifest.getListOrEmpty("chunks").compoundStream().toList();
        if (entries.isEmpty() || entries.size() != metas.get(name).totalChunks || !name.equals(manifest.getStringOr("name", "")))
            throw new IOException("无效全局备份清单: " + name);
        List<Target> plan = new ArrayList<>(entries.size());
        Set<ChunkKey> seen = new HashSet<>();
        for (var row : entries) {
            String dim = row.getString("dim").orElseThrow();
            int x = row.getInt("x").orElseThrow(), z = row.getInt("z").orElseThrow();
            String hash = row.getStringOr("hash", "");
            ServerLevel w = server.getLevel(ResourceKey.create(Registries.DIMENSION, Identifier.parse(dim)));
            if (w == null || !hash.matches("[0-9a-f]{64}") || !seen.add(new ChunkKey(dim, x, z)))
                throw new IOException("无效维度或区块记录: " + dim + " " + x + "," + z);
            Target target = new Target(w, x, z, hash);
            readVerified(target);
            plan.add(target);
        }
        return plan;
    }

    String restore(MinecraftServer server, String name) throws Exception {
        if (!server.isSameThread()) throw new IllegalStateException("Wrong thread");
        long start = System.nanoTime();
        List<Target> plan = preflight(server, name);
        List<Map.Entry<ServerLevel, LevelChunk>> before = new ArrayList<>(plan.size());
        for (var t : plan) before.add(Map.entry(t.level(), t.level().getChunk(t.x(), t.z())));
        String id = "undo-g-" + UUID.randomUUID();
        undo.write(server, id, before);
        var rollback = undo.preflight(server, id);
        if (rollback.size() != plan.size()) throw new IOException("Undo 区块数量不符");
        try {
            install(plan);
        } catch (Exception failure) {
            try {
                undo.install(rollback);
            } catch (Exception rollbackFailure) {
                failure.addSuppressed(rollbackFailure);
                server.tickRateManager().setFrozen(true);
                throw new IOException("全局回档与自动还原均失败，已冻结运算，保护快照 " + id, failure);
            }
            throw new IOException("全局回档失败，已回填保护快照 " + id + ": " + failure.getMessage(), failure);
        }
        return "restored global " + name + " chunks=" + plan.size() + " undo=" + id
                + " ms=" + (System.nanoTime() - start) / 1_000_000L;
    }

    private void install(List<Target> plan) throws Exception {
        List<Map.Entry<ServerLevel, CompoundTag>> ridingBots = new ArrayList<>();
        for (Target target : plan)
            restoreChunkBlob(target.level(), target.x(), target.z(), readVerified(target), ridingBots);
        for (var pair : ridingBots) CarpetState.reattachVehicle(pair.getKey(), pair.getValue());
    }

    private static void restoreChunkBlob(ServerLevel w, int cx, int cz, CompoundTag blobRoot,
                                         List<Map.Entry<ServerLevel, CompoundTag>> ridingBots) throws Exception {
        ChunkPos cp = new ChunkPos(cx, cz);
        LevelChunk chunk = w.getChunk(cx, cz);
        CompoundTag chunkTag = blobRoot.getCompound("chunk").orElseThrow(() -> new IOException("Missing chunk tag"));
        CompoundTag runtime = blobRoot.getCompound("runtime").orElse(new CompoundTag());

        BoundingBox chunkBounds = new BoundingBox(
                cp.getMinBlockX(), w.getMinY(), cp.getMinBlockZ(),
                cp.getMaxBlockX(), w.getMaxY(), cp.getMaxBlockZ()
        );
        AABB chunkAabb = new AABB(
                cp.getMinBlockX(), w.getMinY(), cp.getMinBlockZ(),
                cp.getMaxBlockX() + 1.0, w.getMaxY() + 1.0, cp.getMaxBlockZ() + 1.0
        );

        // 1. Discard existing non-player entities in this chunk without triggering drop side effects
        List<Entity> existing = w.getEntities((Entity) null, chunkAabb,
                e -> !(e instanceof ServerPlayer) && !e.isRemoved()
                        && !Snapshot.involvesRealPlayer(e.getRootVehicle())
                        && inChunk(e.getRootVehicle().blockPosition(), cp));
        existing.forEach(Snapshot::discardQuietly);

        // 2. Parse chunk sections and prepare target BEs (preserving unchanged non-ticking BEs)
        SerializableChunkData parsed = SerializableChunkData.parse(w, w.palettedContainerFactory(), chunkTag);
        Map<Integer, LevelChunkSection> sectionsByY = new HashMap<>();
        for (SerializableChunkData.SectionData sd : parsed.sectionData()) {
            if (sd.chunkSection() != null) {
                sectionsByY.put(sd.y(), sd.chunkSection());
            }
        }
        Map<BlockPos, CompoundTag> beNbtByPos = new LinkedHashMap<>();
        for (CompoundTag beTag : chunkTag.getListOrEmpty("block_entities").compoundStream().toList()) {
            BlockPos pos = new BlockPos(beTag.getIntOr("x", 0), beTag.getIntOr("y", 0), beTag.getIntOr("z", 0));
            beNbtByPos.put(pos, beTag);
        }
        Set<BlockPos> tickingBe = new HashSet<>();
        for (var ticker : w.blockEntityTickers) {
            BlockPos tp = ticker.getPos();
            if (tp != null && !ticker.isRemoved() && inChunk(tp, cp)) tickingBe.add(tp);
        }
        BlockState air = Blocks.AIR.defaultBlockState();
        Set<BlockPos> preservedBe = new HashSet<>();
        for (BlockPos bePos : chunk.getBlockEntitiesPos()) {
            BlockEntity liveBe = w.getBlockEntity(bePos);
            CompoundTag targetNbt = beNbtByPos.get(bePos);
            BlockState liveState = w.getBlockState(bePos);
            LevelChunkSection targetSec = sectionsByY.get(bePos.getY() >> 4);
            BlockState targetState = targetSec != null
                    ? targetSec.getBlockState(bePos.getX() & 15, bePos.getY() & 15, bePos.getZ() & 15)
                    : air;
            if (liveBe != null && targetNbt != null && liveState == targetState
                    && !(liveBe instanceof PistonMovingBlockEntity)
                    && !tickingBe.contains(bePos)
                    && liveState.getTicker(w, liveBe.getType()) == null
                    && targetNbt.equals(chunk.getBlockEntityNbtForSaving(bePos, w.registryAccess()))) {
                preservedBe.add(bePos);
            } else {
                w.removeBlockEntity(bePos);
            }
        }

        // 3. Restore all block states quietly
        int baseX = cp.getMinBlockX();
        int baseZ = cp.getMinBlockZ();
        List<BlockPos> changedChests = new ArrayList<>();
        for (int secY = w.getMinSectionY(); secY <= w.getMaxSectionY(); secY++) {
            LevelChunkSection section = sectionsByY.get(secY);
            if ((section == null || section.hasOnlyAir()) && chunk.getSection(w.getSectionIndexFromSectionY(secY)).hasOnlyAir()) continue;
            int baseY = secY << 4;
            for (int ly = 0; ly < 16; ly++) {
                int wy = baseY + ly;
                if (wy < w.getMinY() || wy > w.getMaxY()) continue;
                for (int lz = 0; lz < 16; lz++) {
                    for (int lx = 0; lx < 16; lx++) {
                        BlockState target = section != null ? section.getBlockState(lx, ly, lz) : air;
                        BlockPos pos = new BlockPos(baseX + lx, wy, baseZ + lz);
                        BlockState current = w.getBlockState(pos);
                        if (current != target) {
                            w.setBlock(pos, target, Snapshot.QUIET);
                            if (target.getBlock() instanceof ChestBlock || current.getBlock() instanceof ChestBlock) {
                                changedChests.add(pos);
                            }
                        }
                    }
                }
            }
        }

        // 4. Restore non-preserved block entities in runtime ticker order + apply moving piston fields
        Map<BlockPos, CompoundTag> pistonOverlay = new HashMap<>();
        List<BlockPos> orderedPos = new ArrayList<>();
        Set<BlockPos> seen = new HashSet<>();
        for (CompoundTag ord : runtime.getListOrEmpty("beOrder").compoundStream().toList()) {
            BlockPos pos = BlockPos.of(ord.getLongOr("pos", 0L));
            if (beNbtByPos.containsKey(pos) && seen.add(pos)) {
                orderedPos.add(pos);
                if (ord.contains("progress")) pistonOverlay.put(pos, ord);
            }
        }
        for (BlockPos pos : beNbtByPos.keySet()) {
            if (seen.add(pos)) orderedPos.add(pos);
        }

        // Clear any default BEs created by setBlock, then load saved BEs in order
        for (BlockPos pos : orderedPos) {
            if (!preservedBe.contains(pos)) w.removeBlockEntity(pos);
        }
        for (BlockPos pos : orderedPos) {
            if (preservedBe.contains(pos)) continue;
            CompoundTag nbt = beNbtByPos.get(pos).copy();
            BlockState st = w.getBlockState(pos);
            BlockEntity be = BlockEntity.loadStatic(pos, st, nbt, w.registryAccess());
            if (be == null) throw new IOException("无法还原方块实体 " + pos);
            w.setBlockEntity(be);
            if (be instanceof PistonMovingBlockEntity piston) {
                CompoundTag ov = pistonOverlay.get(pos);
                if (ov != null) {
                    piston.progress = ov.getFloatOr("progress", piston.progress);
                    piston.progressO = ov.getFloatOr("previous", piston.progressO);
                    piston.lastTicked = w.getGameTime() + ov.getLongOr("last", 0L);
                    piston.deathTicks = ov.getIntOr("death", piston.deathTicks);
                }
            } else if (be instanceof BeaconBlockEntity beacon) {
                beacon.levels = nbt.getIntOr("Levels", 0);
            }
            w.getChunkSource().blockChanged(pos);
            if (st.getBlock() instanceof ChestBlock) changedChests.add(pos);
        }
        for (BlockPos p : changedChests) {
            BlockState st = w.getBlockState(p);
            if (st.getBlock() instanceof ChestBlock && st.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
                w.getChunkSource().blockChanged(p.relative(ChestBlock.getConnectedDirection(st)));
            }
        }

        // 5. Include still-packed ticks on FULL border chunks in clearArea.
        chunk.unpackTicks(w.getGameTime());
        restoreTicks(w, chunkBounds, runtime.getListOrEmpty("bt"), w.getBlockTicks(), BuiltInRegistries.BLOCK);
        restoreTicks(w, chunkBounds, runtime.getListOrEmpty("ft"), w.getFluidTicks(), BuiltInRegistries.FLUID);

        // 6. Restore block events
        w.clearBlockEvents(chunkBounds);
        for (CompoundTag ev : runtime.getListOrEmpty("events").compoundStream().toList()) {
            String blockKey = ev.getStringOr("block", "");
            if (blockKey.isEmpty()) continue;
            Block blk = BuiltInRegistries.BLOCK.getValue(Identifier.parse(blockKey));
            if (blk != null) {
                w.blockEvent(BlockPos.of(ev.getLongOr("pos", 0L)), blk, ev.getIntOr("a", 0), ev.getIntOr("b", 0));
            }
        }

        // 7. Restore non-player entities
        for (CompoundTag entTag : runtime.getListOrEmpty("entities").compoundStream().toList()) {
            Entity loaded = EntityType.loadEntityRecursive(entTag.copy(), w, EntitySpawnReason.LOAD, EntityProcessor.NOP);
            if (loaded == null) throw new IOException("无法还原实体 " + entTag.getStringOr("id", "?"));
            loaded.tickCount = entTag.getIntOr("msAge", loaded.tickCount);
            boolean conflict = false;
            for (Entity part : loaded.getSelfAndPassengers().toList()) {
                Entity dup = w.getEntityInAnyDimension(part.getUUID());
                if (dup != null && !dup.isRemoved()) {
                    if (dup instanceof ServerPlayer || Snapshot.involvesRealPlayer(dup.getRootVehicle())) {
                        conflict = true;
                        break;
                    }
                    Snapshot.discardQuietly(dup);
                }
            }
            if (conflict || !w.tryAddFreshEntityWithPassengers(loaded))
                throw new IOException("无法安全还原实体 " + loaded.getUUID());
        }

        // 8. Restore Carpet fake players captured in this chunk (respawning them if killed/offline)
        for (CompoundTag botTag : runtime.getListOrEmpty("bots").compoundStream().toList()) {
            CarpetState.restore(w, botTag);
            if (!botTag.getStringOr("vehicle", "").isEmpty()) ridingBots.add(Map.entry(w, botTag));
        }

        chunk.markUnsaved();
    }

    private static <T> void restoreTicks(ServerLevel w, BoundingBox box, ListTag list,
                                         LevelTicks<T> ticks, Registry<T> registry) {
        ticks.clearArea(box);
        for (CompoundTag t : list.compoundStream().toList()) {
            String key = t.getStringOr("id", "");
            if (key.isEmpty()) continue;
            T value = registry.getValue(Identifier.parse(key));
            if (value == null) continue;
            int prioIdx = Math.clamp(t.getIntOr("priority", 0), 0, TickPriority.values().length - 1);
            ticks.schedule(new ScheduledTick<>(
                    value,
                    BlockPos.of(t.getLongOr("pos", 0L)),
                    w.getGameTime() + t.getLongOr("delay", 0L),
                    TickPriority.values()[prioIdx],
                    w.nextSubTickCount()
            ));
        }
    }

    String delete(String name) throws IOException {
        Meta m = metas.get(name);
        if (m == null) throw new IOException("全局备份不存在: " + name);
        return deleteMany(Map.of(name, m.createdAt));
    }

    String deleteMany(Map<String, Long> selected) throws IOException {
        for (var item : selected.entrySet()) {
            String name = item.getKey();
            Meta m = metas.get(name);
            if (!name.matches("[a-zA-Z0-9_-]{1,48}") || m == null || m.createdAt != item.getValue()
                    || !Files.isRegularFile(manifestsDir.resolve(name + ".nbt.gz")))
                throw new IOException("全局备份已变化: " + name);
        }
        try {
            for (var name : selected.keySet()) Files.delete(manifestsDir.resolve(name + ".nbt.gz"));
        } finally {
            loadExistingManifests();
            writeCatalogQuietly();
        }

        // PrimeBackup-style blob GC: collect all hashes still referenced by remaining manifests.
        Set<String> referenced = new HashSet<>();
        if (Files.isDirectory(manifestsDir)) {
            try (var stream = Files.list(manifestsDir)) {
                for (Path p : stream.filter(f -> f.getFileName().toString().endsWith(".nbt.gz")).toList()) {
                    try {
                        CompoundTag tag = NbtIo.readCompressed(p, NbtAccounter.create(128L << 20));
                        for (CompoundTag c : tag.getListOrEmpty("chunks").compoundStream().toList()) {
                            String h = c.getStringOr("hash", "");
                            if (!h.isEmpty()) referenced.add(h);
                        }
                    } catch (Exception ex) {
                        throw new IOException("清单不可读，已停止回收数据: " + p, ex);
                    }
                }
            }
        }

        int gcCount = 0;
        long gcBytes = 0;
        if (Files.isDirectory(blobsDir)) {
            try (var walk = Files.walk(blobsDir)) {
                for (Path p : walk.filter(Files::isRegularFile).toList()) {
                    String fn = p.getFileName().toString();
                    if (!fn.endsWith(".nbt.gz")) continue;
                    String hash = fn.substring(0, fn.length() - ".nbt.gz".length());
                    if (!referenced.contains(hash)) {
                        gcBytes += Files.size(p);
                        Files.deleteIfExists(p);
                        gcCount++;
                    }
                }
            }
        }
        long kb = (gcBytes + 1023L) / 1024L;
        return "deleted global " + selected.size() + " (GC freed " + gcCount + " blobs, " + kb + "KB)";
    }

    private void writeCatalogQuietly() {
        try {
            Files.createDirectories(root);
            StringBuilder sb = new StringBuilder();
            sb.append("{\"type\":\"global\",\"items\":[");
            List<Meta> list = new ArrayList<>(metas.values());
            Collections.reverse(list); // newest first
            boolean first = true;
            for (Meta m : list) {
                if (!first) sb.append(',');
                first = false;
                sb.append("{\"name\":").append(Archive.jsonStr(m.name))
                  .append(",\"created_at\":").append(m.createdAt)
                  .append(",\"size_bytes\":").append(m.sizeBytes)
                  .append(",\"tick\":").append(m.tick)
                  .append(",\"active_chunks\":").append(m.activeChunks)
                  .append(",\"total_chunks\":").append(m.totalChunks)
                  .append(",\"new_blobs\":").append(m.newBlobs)
                  .append(",\"reused_blobs\":").append(m.reusedBlobs)
                  .append(",\"dimensions\":[");
                for (int i = 0; i < m.dimensions.size(); i++) {
                    if (i > 0) sb.append(',');
                    sb.append(Archive.jsonStr(m.dimensions.get(i)));
                }
                sb.append("]}");
            }
            sb.append("]}");
            Path catalog = root.resolve("catalog.json");
            Path tmp = Files.createTempFile(root, "catalog-", ".tmp");
            try {
                Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8);
                Files.move(tmp, catalog, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException e) {
            MachineState.LOG.warn("Failed to write global catalog.json", e);
        }
    }

    private static CompoundTag captureChunkBlob(ServerLevel w, LevelChunk chunk, String dimId) throws Exception {
        ChunkPos cp = chunk.getPos();
        CompoundTag root = new CompoundTag();
        root.putInt("schema", 1);
        root.putString("dim", dimId);
        root.putInt("cx", cp.x);
        root.putInt("cz", cp.z);

        // Full chunk snapshot via vanilla SerializableChunkData; strip volatile tick counters for dedup.
        CompoundTag chunkData = SerializableChunkData.copyOf(w, chunk).write();
        chunkData.remove("LastUpdate");
        chunkData.remove("InhabitedTime");
        chunkData.getList("block_entities").ifPresent(beList -> {
            List<CompoundTag> sorted = new ArrayList<>(beList.compoundStream().toList());
            sorted.sort(Comparator.comparingInt((CompoundTag t) -> t.getIntOr("x", 0))
                    .thenComparingInt(t -> t.getIntOr("y", 0))
                    .thenComparingInt(t -> t.getIntOr("z", 0)));
            ListTag outList = new ListTag();
            outList.addAll(sorted);
            chunkData.put("block_entities", outList);
        });
        root.put("chunk", chunkData);

        // Runtime machine-state overlay for this chunk (pistons, tick subTickOrder, block events, entities, bots).
        CompoundTag runtime = new CompoundTag();
        ListTag bes = new ListTag();
        Set<BlockPos> bePositions = new LinkedHashSet<>();
        for (var ticker : w.blockEntityTickers) {
            BlockPos tp = ticker.getPos();
            if (tp != null && !ticker.isRemoved() && inChunk(tp, cp)) {
                bePositions.add(tp);
            }
        }
        TreeSet<BlockPos> otherBe = new TreeSet<>(chunk.getBlockEntitiesPos());
        bePositions.addAll(otherBe);
        for (BlockPos p : bePositions) {
            BlockEntity be = w.getBlockEntity(p);
            if (be == null) continue;
            CompoundTag t = new CompoundTag();
            t.putLong("pos", p.asLong());
            if (be instanceof PistonMovingBlockEntity piston) {
                t.putFloat("progress", piston.progress);
                t.putFloat("previous", piston.progressO);
                t.putLong("last", piston.lastTicked - w.getGameTime());
                t.putInt("death", piston.deathTicks);
            }
            bes.add(t);
        }
        runtime.put("beOrder", bes);

        List<ScheduledTick<Block>> bt = new ArrayList<>();
        Snapshot.allTicks(w, (LevelChunkTicks<Block>) chunk.getBlockTicks()).forEach(bt::add);
        runtime.put("bt", encodeTicks(w, bt, BuiltInRegistries.BLOCK));

        List<ScheduledTick<Fluid>> ft = new ArrayList<>();
        Snapshot.allTicks(w, (LevelChunkTicks<Fluid>) chunk.getFluidTicks()).forEach(ft::add);
        runtime.put("ft", encodeTicks(w, ft, BuiltInRegistries.FLUID));

        ListTag events = new ListTag();
        for (var e : w.blockEvents) {
            if (inChunk(e.pos(), cp)) {
                CompoundTag t = new CompoundTag();
                t.putLong("pos", e.pos().asLong());
                t.putString("block", BuiltInRegistries.BLOCK.getKey(e.block()).toString());
                t.putInt("a", e.paramA());
                t.putInt("b", e.paramB());
                events.add(t);
            }
        }
        runtime.put("events", events);

        AABB chunkBox = new AABB(
                cp.getMinBlockX(), w.getMinY(), cp.getMinBlockZ(),
                cp.getMaxBlockX() + 1.0, w.getMaxY() + 1.0, cp.getMaxBlockZ() + 1.0
        );
        List<Entity> chunkEntities = w.getEntities((Entity) null, chunkBox,
                e -> !e.isRemoved() && inChunk(e.blockPosition(), cp));
        chunkEntities.sort(Comparator.comparing(Entity::getUUID));

        ListTag entitiesTag = new ListTag();
        ListTag botsTag = new ListTag();
        for (Entity e : chunkEntities) {
            if (e instanceof ServerPlayer sp) {
                if (CarpetState.isNonShadowFake(sp)) {
                    botsTag.add(CarpetState.capture(sp));
                }
                continue;
            }
            if (e.isPassenger()) continue;
            if (Snapshot.involvesRealPlayer(e)) continue;
            var out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, w.registryAccess());
            if (e.save(out)) {
                CompoundTag tag = out.buildResult();
                tag.putInt("msAge", e.tickCount);
                entitiesTag.add(tag);
            }
        }
        runtime.put("entities", entitiesTag);
        runtime.put("bots", botsTag);

        root.put("runtime", runtime);
        return root;
    }

    private static boolean inChunk(BlockPos pos, ChunkPos cp) {
        return (pos.getX() >> 4) == cp.x && (pos.getZ() >> 4) == cp.z;
    }

    private static <T> ListTag encodeTicks(ServerLevel w, List<ScheduledTick<T>> list, Registry<T> registry) {
        list.sort(Comparator.comparingLong(ScheduledTick::subTickOrder));
        ListTag tags = new ListTag();
        for (var tick : list) {
            CompoundTag n = new CompoundTag();
            n.putLong("pos", tick.pos().asLong());
            n.putString("id", Objects.toString(registry.getKey(tick.type()), ""));
            n.putLong("delay", tick.triggerTick() - w.getGameTime());
            n.putInt("priority", tick.priority().ordinal());
            tags.add(n);
        }
        return tags;
    }

    private static byte[] serializeUncompressed(CompoundTag tag) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(8192);
        try (DataOutputStream dos = new DataOutputStream(baos)) {
            NbtIo.write(tag, dos);
        }
        return baos.toByteArray();
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }
}
