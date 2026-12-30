package dev.machinestate;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.*;
import net.minecraft.server.level.ServerLevel;

/** Region snapshot archive. Supports both session-isolated mode (Bench) and persistent cross-restart mode (schema=2). */
final class Archive {
    static final long MAX_FILE_BYTES = 1L << 30; // 1 GiB compressed snapshot file limit
    static final long MAX_NBT_BYTES = 2L << 30;  // 2 GiB uncompressed NBT readback headroom

    private static final Pattern CATALOG_ITEM_RE = Pattern.compile(
            "\"name\"\\s*:\\s*\"([^\"]+)\".*?\"sha256\"\\s*:\\s*\"([0-9a-fA-F]{64})\"");

    record Entry(Path path, byte[] digest, long tick, long createdAt, long sizeBytes,
                 String dimension, BlockPos lo, BlockPos hi) {}

    private final Path base;
    private final Path dir;
    private final boolean persistent;
    final Archive undo;
    private static final Pattern LEGACY_UNDO = Pattern.compile(
            "undo-[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");
    private final Map<String, Entry> entries = new LinkedHashMap<>();

    /** Session-isolated archive (used by Bench). */
    Archive(Path base) {
        this(base, false, new Archive(base.resolve("undo"), false, null));
    }

    /** When persistent=true, stores schema=2 snapshots in base/snapshots/ and reloads them on server restart. */
    Archive(Path base, boolean persistent) {
        this(base, persistent, new Archive(base.resolveSibling("undo").resolve("region"), persistent, null));
        if (persistent) migrateLegacyUndo();
    }

    Archive(Path base, boolean persistent, Archive protection) {
        undo = protection == null ? this : protection;
        this.base = base;
        this.persistent = persistent;
        this.dir = persistent ? base.resolve("snapshots") : base.resolve(UUID.randomUUID().toString());
        if (persistent) {
            loadExisting();
        }
        writeCatalogQuietly();
    }

    // Legacy automatic IDs were exactly undo-<random UUID v4>. Leave other undo-* names alone.
    private void migrateLegacyUndo() {
        boolean moved = false;
        for (var name : List.copyOf(entries.keySet())) {
            if (!LEGACY_UNDO.matcher(name).matches()) continue;
            var old = entries.get(name);
            var dest = undo.dir.resolve(old.path.getFileName());
            try {
                Files.createDirectories(undo.dir);
                if (Files.exists(dest)) throw new FileAlreadyExistsException(dest.toString());
                Files.move(old.path, dest, StandardCopyOption.ATOMIC_MOVE);
                undo.entries.put(name, new Entry(dest, old.digest, old.tick, old.createdAt,
                        old.sizeBytes, old.dimension, old.lo, old.hi));
                entries.remove(name);
                moved = true;
            } catch (IOException ex) {
                MachineState.LOG.warn("Kept original region snapshot {} after migration failure", name, ex);
            }
        }
        if (moved) {
            undo.writeCatalogQuietly();
            writeCatalogQuietly();
        }
    }

    Set<String> names() { return Collections.unmodifiableSet(entries.keySet()); }

    Entry entry(String name) { return entries.get(name); }

    private void loadExisting() {
        entries.clear();
        if (!Files.isDirectory(dir)) return;
        Map<String, String> recordedDigests = readCatalogDigests();
        List<Map.Entry<String, Entry>> loaded = new ArrayList<>();
        try (var stream = Files.list(dir)) {
            for (Path file : stream.filter(p -> p.getFileName().toString().endsWith(".nbt.gz")).toList()) {
                String fn = file.getFileName().toString();
                String name = fn.substring(0, fn.length() - ".nbt.gz".length());
                if (!name.matches("[a-zA-Z0-9_-]{1,48}")) continue;
                try {
                    long size = Files.size(file);
                    if (size > MAX_FILE_BYTES) {
                        MachineState.LOG.warn("Skipping oversized region snapshot {}", file);
                        continue;
                    }
                    byte[] bytes = Files.readAllBytes(file);
                    byte[] digest = sha(bytes);
                    String expectedHex = recordedDigests.get(name);
                    if (expectedHex != null && !expectedHex.equalsIgnoreCase(hex(digest))) {
                        MachineState.LOG.warn("Skipping region snapshot with checksum mismatch: {}", file);
                        continue;
                    }
                    CompoundTag root = parse(bytes);
                    int schema = root.getIntOr("schema", 0);
                    if (schema < Snapshot.SCHEMA) {
                        MachineState.LOG.warn("Skipping legacy schema={} region snapshot across restart: {}", schema, file);
                        continue;
                    }
                    CompoundTag state = root.getCompound("state").orElseThrow();
                    long tick = root.getLongOr("tick", 0L);
                    long createdAt = root.getLongOr("createdAt", Files.getLastModifiedTime(file).toMillis());
                    String dim = cleanDim(state.getStringOr("dimension", "minecraft:overworld"));
                    BlockPos lo = BlockPos.of(state.getLong("lo").orElseThrow());
                    BlockPos hi = BlockPos.of(state.getLong("hi").orElseThrow());
                    loaded.add(Map.entry(name, new Entry(file, digest, tick, createdAt, size, dim, lo, hi)));
                } catch (Exception ex) {
                    MachineState.LOG.warn("Failed to reload region snapshot {}", file, ex);
                }
            }
        } catch (IOException ex) {
            MachineState.LOG.warn("Failed to scan persisted region snapshots in {}", dir, ex);
        }
        loaded.sort(Comparator.comparingLong(e -> e.getValue().createdAt));
        for (var e : loaded) {
            entries.put(e.getKey(), e.getValue());
        }
        if (!entries.isEmpty()) {
            MachineState.LOG.info("Reloaded {} persisted region snapshot(s) from {}", entries.size(), dir);
        }
    }

    private Map<String, String> readCatalogDigests() {
        Map<String, String> map = new HashMap<>();
        Path catalog = base.resolve("catalog.json");
        if (!Files.isRegularFile(catalog)) return map;
        try {
            String raw = Files.readString(catalog, StandardCharsets.UTF_8);
            Matcher m = CATALOG_ITEM_RE.matcher(raw);
            while (m.find()) {
                map.put(m.group(1), m.group(2));
            }
        } catch (IOException ex) {
            MachineState.LOG.warn("Failed reading region catalog digests", ex);
        }
        return map;
    }

    Entry write(String name, Snapshot s, long tick) throws Exception {
        if (undo != this && LEGACY_UNDO.matcher(name).matches()) throw new IllegalArgumentException("自动 Undo 名称已保留");
        if (!name.matches("[a-zA-Z0-9_-]{1,48}") || entries.containsKey(name))
            throw new IllegalArgumentException("Invalid or duplicate snapshot name");
        Files.createDirectories(dir);
        Path file = dir.resolve(name + ".nbt.gz");
        if (persistent && Files.exists(file))
            throw new IllegalArgumentException("Duplicate snapshot name: " + name);
        var root = new CompoundTag();
        long now = System.currentTimeMillis();
        root.putInt("schema", Snapshot.SCHEMA);
        root.putLong("tick", tick);
        root.putLong("createdAt", now);
        root.put("state", s.data());
        Path tmp = Files.createTempFile(dir, "pending-", ".tmp");
        try {
            NbtIo.writeCompressed(root, tmp);
            if (Files.size(tmp) > MAX_FILE_BYTES) throw new IOException("Snapshot exceeds 1 GiB limit");
            byte[] bytes = Files.readAllBytes(tmp);
            if (!root.equals(parse(bytes))) throw new IOException("Snapshot readback failed");
            String dim = cleanDim(s.data().getStringOr("dimension", "minecraft:overworld"));
            Entry entry = new Entry(file, sha(bytes), tick, now, bytes.length, dim, s.area().lo(), s.area().hi());
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE);
            entries.put(name, entry);
            writeCatalogQuietly();
            return entry;
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    void delete(String name) throws IOException {
        Entry e = entries.get(name);
        if (e == null) throw new IOException("不存在区域备份: " + name);
        deleteMany(Map.of(name, e.createdAt));
    }

    void deleteMany(Map<String, Long> selected) throws IOException {
        for (var item : selected.entrySet()) {
            var e = entries.get(item.getKey());
            if (e == null || e.createdAt != item.getValue() || !Files.isRegularFile(e.path))
                throw new IOException("区域备份已变化: " + item.getKey());
        }
        try {
            for (var id : selected.keySet()) {
                Files.delete(entries.get(id).path);
                entries.remove(id);
            }
        } finally {
            writeCatalogQuietly();
        }
    }

    private static byte[] sha(byte[] bytes) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(bytes);
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static CompoundTag parse(byte[] bytes) throws IOException {
        return NbtIo.readCompressed(new ByteArrayInputStream(bytes), NbtAccounter.create(MAX_NBT_BYTES));
    }

    Snapshot read(String name) throws Exception {
        var e = entries.get(name);
        if (e == null) throw new IOException("Unknown snapshot: " + name);
        if (Files.size(e.path) > MAX_FILE_BYTES) throw new IOException("Archive too large (>1 GiB)");
        var bytes = Files.readAllBytes(e.path);
        if (!MessageDigest.isEqual(sha(bytes), e.digest)) throw new IOException("Snapshot checksum mismatch");
        var n = parse(bytes).getCompound("state").orElseThrow();
        return new Snapshot(new Region(BlockPos.of(n.getLong("lo").orElseThrow()), BlockPos.of(n.getLong("hi").orElseThrow())), n);
    }

    String restore(ServerLevel w, String name) throws Exception {
        Snapshot s = read(name);
        Snapshot before = Snapshot.capture(w, s.area());
        s.check(w, before);
        String undo = "undo-" + UUID.randomUUID();
        this.undo.write(undo, before, w.getGameTime());
        try {
            installAndCheck(w, s);
        } catch (Exception ex) {
            try {
                installAndCheck(w, before);
            } catch (Exception rollback) {
                ex.addSuppressed(rollback);
                w.getServer().tickRateManager().setFrozen(true);
                MachineState.LOG.error("Rollback failed. Simulation frozen. Protection snapshot {}", undo, rollback);
            }
            throw ex;
        }
        return undo;
    }

    static void installAndCheck(ServerLevel w, Snapshot s) throws Exception {
        s.install(w);
        var actual = Snapshot.capture(w, s.area());
        String mismatch = diffPostRestore(s, actual);
        if (!mismatch.isEmpty()) {
            logPostRestoreMismatch(mismatch, s, actual);
            throw new IOException("Post-restore mismatch: " + mismatch);
        }
    }

    static String diffPostRestore(Snapshot expected, Snapshot actual) {
        List<String> fields = new ArrayList<>();
        for (var key : expected.data().keySet()) {
            if ("be".equals(key)) {
                if (!beEqual(expected, actual)) fields.add(key);
            } else if ("bots".equals(key)) {
                if (!savedBotsMatched(expected, actual)) fields.add(key);
            } else if ("entities".equals(key)) {
                if (!entitiesEqual(expected, actual)) fields.add(key);
            } else if (!Objects.equals(expected.data().get(key), actual.data().get(key))) {
                fields.add(key);
            }
        }
        return String.join(",", fields);
    }

    /** Exact entity set equality by UUID (tolerant of EntityLookup iteration order, strict on count and NBT). */
    private static boolean entitiesEqual(Snapshot expected, Snapshot actual) {
        if (Objects.equals(expected.data().get("entities"), actual.data().get("entities"))) return true;
        var la = expected.list("entities");
        var lb = actual.list("entities");
        if (la.size() != lb.size()) return false;
        Map<Tag, CompoundTag> byUuid = new HashMap<>(la.size() * 2);
        for (var t : la) {
            Tag uuid = t.get("UUID");
            if (uuid == null || byUuid.put(uuid, t) != null) return false;
        }
        for (var t : lb) {
            Tag uuid = t.get("UUID");
            if (uuid == null) return false;
            if (!Objects.equals(byUuid.get(uuid), t)) return false;
        }
        return true;
    }

    private static void logPostRestoreMismatch(String mismatch, Snapshot expected, Snapshot actual) {
        var expEnts = expected.list("entities");
        var actEnts = actual.list("entities");
        StringBuilder detail = new StringBuilder();
        detail.append("fields=").append(mismatch);
        if (mismatch.contains("entities")) {
            detail.append(" expectedEntities=").append(expEnts.size())
                  .append(" actualEntities=").append(actEnts.size());
            Map<Tag, CompoundTag> expMap = new HashMap<>(expEnts.size() * 2);
            for (var t : expEnts) {
                Tag u = t.get("UUID");
                if (u != null) expMap.put(u, t);
            }
            Map<String, Integer> extraTypes = new TreeMap<>();
            Map<String, Integer> missingTypes = new TreeMap<>();
            Set<Tag> seenAct = new HashSet<>(actEnts.size() * 2);
            String firstNbtDiff = null;
            for (var t : actEnts) {
                Tag u = t.get("UUID");
                if (u != null) seenAct.add(u);
                CompoundTag exp = u != null ? expMap.get(u) : null;
                if (exp == null) {
                    extraTypes.merge(t.getStringOr("id", "?"), 1, Integer::sum);
                } else if (firstNbtDiff == null && !exp.equals(t)) {
                    Set<String> diffKeys = new TreeSet<>();
                    for (String k : exp.keySet()) if (!Objects.equals(exp.get(k), t.get(k))) diffKeys.add(k);
                    for (String k : t.keySet()) if (!exp.contains(k)) diffKeys.add(k);
                    firstNbtDiff = t.getStringOr("id", "?") + " keys=" + diffKeys;
                }
            }
            for (var e : expMap.entrySet()) {
                if (!seenAct.contains(e.getKey())) {
                    missingTypes.merge(e.getValue().getStringOr("id", "?"), 1, Integer::sum);
                }
            }
            if (!extraTypes.isEmpty()) detail.append(" extra=").append(extraTypes);
            if (!missingTypes.isEmpty()) detail.append(" missing=").append(missingTypes);
            if (firstNbtDiff != null) detail.append(" nbtDiff=").append(firstNbtDiff);
        }
        if (mismatch.contains("be")) {
            var expBe = expected.list("be");
            var actBe = actual.list("be");
            detail.append(" expectedBe=").append(expBe.size()).append(" actualBe=").append(actBe.size());
            Map<Long, CompoundTag> expMap = new HashMap<>(expBe.size() * 2);
            for (var t : expBe) expMap.put(t.getLongOr("pos", 0L), t);
            Set<Long> seenAct = new HashSet<>(actBe.size() * 2);
            int extraBe = 0, missingBe = 0, diffBe = 0;
            String firstBeDiff = null;
            for (var t : actBe) {
                long posLong = t.getLongOr("pos", 0L);
                seenAct.add(posLong);
                CompoundTag exp = expMap.get(posLong);
                if (exp == null) {
                    extraBe++;
                } else if (!exp.equals(t)) {
                    diffBe++;
                    if (firstBeDiff == null) {
                        BlockPos bp = BlockPos.of(posLong);
                        CompoundTag en = exp.getCompound("nbt").orElse(new CompoundTag());
                        CompoundTag an = t.getCompound("nbt").orElse(new CompoundTag());
                        Set<String> diffKeys = new TreeSet<>();
                        for (String k : en.keySet()) if (!Objects.equals(en.get(k), an.get(k))) diffKeys.add("nbt." + k);
                        for (String k : an.keySet()) if (!en.contains(k)) diffKeys.add("nbt." + k);
                        for (String k : exp.keySet()) if (!"nbt".equals(k) && !Objects.equals(exp.get(k), t.get(k))) diffKeys.add(k);
                        for (String k : t.keySet()) if (!"nbt".equals(k) && !exp.contains(k)) diffKeys.add(k);
                        firstBeDiff = en.getStringOr("id", "?") + "@" + bp.toShortString() + " keys=" + diffKeys;
                    }
                }
            }
            for (long posLong : expMap.keySet()) if (!seenAct.contains(posLong)) missingBe++;
            if (extraBe > 0) detail.append(" extraBe=").append(extraBe);
            if (missingBe > 0) detail.append(" missingBe=").append(missingBe);
            if (diffBe > 0) detail.append(" diffBe=").append(diffBe);
            if (firstBeDiff != null) detail.append(" firstBeDiff=").append(firstBeDiff);
        }
        if (mismatch.contains("bots")) {
            detail.append(" expectedBots=").append(expected.list("bots").size())
                  .append(" actualBots=").append(actual.list("bots").size());
        }
        MachineState.LOG.warn("Post-restore mismatch detail: {}", detail);
    }

    /** Every bot present in expected must exist identically in actual; extra untouched AFK bots in actual are allowed. */
    private static boolean savedBotsMatched(Snapshot expected, Snapshot actual) {
        if (Objects.equals(expected.data().get("bots"), actual.data().get("bots"))) return true;
        var exp = expected.list("bots");
        if (exp.isEmpty()) return true;
        Map<String, CompoundTag> actByUuid = new HashMap<>();
        Map<String, CompoundTag> actByName = new HashMap<>();
        for (var t : actual.list("bots")) {
            String u = t.getStringOr("uuid", "");
            if (!u.isEmpty()) actByUuid.put(u, t);
            String nm = t.getStringOr("name", "");
            if (!nm.isEmpty()) actByName.put(nm, t);
        }
        for (var t : exp) {
            String u = t.getStringOr("uuid", "");
            CompoundTag got = actByUuid.get(u);
            if (got == null) {
                String nm = t.getStringOr("name", "");
                if (!nm.isEmpty()) got = actByName.get(nm);
            }
            if (got == null) return false;
            // Compare normalized copy (ignore uuid mismatch only if matched by name with different uuid)
            CompoundTag a = t.copy();
            CompoundTag b = got.copy();
            if (!u.isEmpty() && !u.equals(b.getStringOr("uuid", ""))) {
                a.remove("uuid");
                b.remove("uuid");
            }
            if (!a.equals(b)) return false;
        }
        return true;
    }

    static String diff(Snapshot a, Snapshot b) {
        List<String> fields = new ArrayList<>();
        for (var key : a.data().keySet()) {
            if ("be".equals(key)) {
                if (!beEqual(a, b)) fields.add(key);
            } else if (!Objects.equals(a.data().get(key), b.data().get(key))) {
                fields.add(key);
            }
        }
        return String.join(",", fields);
    }

    private static boolean beEqual(Snapshot a, Snapshot b) {
        if (Objects.equals(a.data().get("be"), b.data().get("be"))) return true;
        var la = a.list("be");
        var lb = b.list("be");
        if (la.size() != lb.size()) return false;
        Map<Long, CompoundTag> ma = new HashMap<>(la.size() * 2);
        List<CompoundTag> pa = new ArrayList<>();
        for (var t : la) {
            ma.put(t.getLongOr("pos", 0L), t);
            if (t.contains("progress")) pa.add(t);
        }
        List<CompoundTag> pb = new ArrayList<>();
        for (var t : lb) {
            if (!Objects.equals(ma.get(t.getLongOr("pos", 0L)), t)) return false;
            if (t.contains("progress")) pb.add(t);
        }
        return pa.equals(pb);
    }

    private void writeCatalogQuietly() {
        try {
            Files.createDirectories(base);
            StringBuilder sb = new StringBuilder();
            sb.append("{\"type\":\"region\",\"items\":[");
            List<Map.Entry<String, Entry>> list = new ArrayList<>(entries.entrySet());
            Collections.reverse(list); // newest first
            boolean first = true;
            for (var item : list) {
                if (!first) sb.append(',');
                first = false;
                Entry e = item.getValue();
                String dimClean = cleanDim(e.dimension);
                sb.append("{\"name\":").append(jsonStr(item.getKey()))
                  .append(",\"sha256\":").append(jsonStr(hex(e.digest)))
                  .append(",\"created_at\":").append(e.createdAt)
                  .append(",\"size_bytes\":").append(e.sizeBytes)
                  .append(",\"tick\":").append(e.tick)
                  .append(",\"dimension\":").append(jsonStr(dimClean))
                  .append(",\"lo\":[").append(e.lo.getX()).append(',').append(e.lo.getY()).append(',').append(e.lo.getZ()).append(']')
                  .append(",\"hi\":[").append(e.hi.getX()).append(',').append(e.hi.getY()).append(',').append(e.hi.getZ()).append(']')
                  .append('}');
            }
            sb.append("]}");
            Path catalog = base.resolve("catalog.json");
            Path tmp = Files.createTempFile(base, "catalog-", ".tmp");
            try {
                Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8);
                Files.move(tmp, catalog, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException e) {
            MachineState.LOG.warn("Failed to write region catalog.json", e);
        }
    }

    static String cleanDim(String raw) {
        if (raw == null) return "minecraft:overworld";
        // ResourceKey.toString() looks like "ResourceKey[minecraft:dimension / minecraft:overworld]"
        int slash = raw.lastIndexOf('/');
        if (slash >= 0 && raw.endsWith("]")) {
            return raw.substring(slash + 1, raw.length() - 1).trim();
        }
        return raw;
    }

    static String jsonStr(String s) {
        StringBuilder out = new StringBuilder(s.length() + 2);
        out.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> out.append(c);
            }
        }
        out.append('"');
        return out.toString();
    }
}
