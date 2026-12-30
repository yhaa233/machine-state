package dev.machinestate;

import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;
import java.nio.file.Path;
import java.util.Arrays;
import static dev.machinestate.MachineState.LOG;

final class Control {
    private Archive archive;
    private GlobalArchive globalArchive;
    private Archive autoRegions;
    private GlobalArchive autoGlobals;
    private final SelectionManager selection = new SelectionManager();
    private Runnable pending;
    private static final String USAGE = "mslive pmake <id> <x1> <z1> <x2> <z2> | make <id> | jmake <player> <id> | wand <player> [toggle|on|off|clear|info] | rback <id> | gback <id> | rdel <id> | gdel <id> | uback <id> | udel <id> | listu | aflush <token> | aresume <token> | save <id> <x1> <y1> <z1> <x2> <y2> <z2> | list | inspect <id> | restore <id> CONFIRM";

    void register() {
        selection.register();
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            Path base = server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize()
                    .resolveSibling("machine-state");
            // Keep region backups and global backups strictly separated on disk; persist region snapshots across restarts.
            archive = new Archive(base.resolve("region"), !Boolean.getBoolean("machinestate.bench"));
            globalArchive = new GlobalArchive(base);
            Path auto = base.resolve("auto");
            autoRegions = new Archive(auto.resolve("region"), !Boolean.getBoolean("machinestate.bench"), archive.undo);
            autoGlobals = new GlobalArchive(auto, globalArchive.undo);
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            pending = null;
            archive = null;
            globalArchive = null;
            autoRegions = null;
            autoGlobals = null;
            selection.reset();
        });
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            selection.tick(server);
            var job = pending;
            pending = null;
            if (job != null) job.run();
        });
        CommandRegistrationCallback.EVENT.register((dispatcher, access, env) -> dispatcher.register(
            Commands.literal("mslive")
                .requires(s -> s.getEntity() == null && s.permissions().hasPermission(Permissions.COMMANDS_OWNER))
                .then(Commands.argument("action", StringArgumentType.greedyString()).executes(ctx ->
                    handle(ctx.getSource(), StringArgumentType.getString(ctx, "action"))))));
    }

    private int handle(CommandSourceStack source, String rawInput) {
        String[] tokens = rawInput.trim().split("\\s+");
        if (tokens.length == 0 || tokens[0].isEmpty()) {
            source.sendFailure(Component.literal("[MachineState] " + USAGE));
            return 0;
        }
        String notifyPlayer = null;
        String[] args = tokens;
        if (tokens[0].startsWith("@") && tokens[0].length() > 1) {
            notifyPlayer = tokens[0].substring(1);
            args = Arrays.copyOfRange(tokens, 1, tokens.length);
            if (args.length == 0) {
                notifyFailure(source, notifyPlayer, USAGE);
                return 0;
            }
        }
        // Wand control does not touch archive or world state; execute immediately on main thread.
        if (args[0].equals("wand")) {
            try {
                String res = runWand(source, args);
                notifySuccess(source, notifyPlayer != null ? notifyPlayer : (args.length >= 2 ? args[1] : null), res);
                return 1;
            } catch (Exception e) {
                notifyFailure(source, notifyPlayer != null ? notifyPlayer : (args.length >= 2 ? args[1] : null), errorMessage(e));
                return 0;
            }
        }
        // Resume autosave executes immediately on server main thread so it is never blocked by pending jobs.
        if (args[0].equals("aresume")) {
            try {
                if (args.length != 2 || !args[1].matches("[a-zA-Z0-9_-]{1,64}")) {
                    throw new IllegalArgumentException(USAGE);
                }
                source.getServer().setAutoSave(true);
                notifySuccess(source, notifyPlayer, "ARESUME_OK token=" + args[1]);
                return 1;
            } catch (Exception e) {
                notifyFailure(source, notifyPlayer, errorMessage(e));
                return 0;
            }
        }
        return queue(source, notifyPlayer, args);
    }

    private String runWand(CommandSourceStack source, String[] a) {
        if (a.length < 2 || a.length > 3) throw new IllegalArgumentException(USAGE);
        ServerPlayer sp = source.getServer().getPlayerList().getPlayerByName(a[1]);
        if (sp == null) throw new IllegalStateException("玩家不在线: " + a[1]);
        String sub = a.length == 3 ? a[2] : "toggle";
        return selection.handleWandCommand(sp, sub);
    }

    private int queue(CommandSourceStack source, String notifyPlayer, String[] args) {
        // Correlate queued work with the MCDR worker, including busy and failure responses.
        boolean job = args.length >= 3 && args[0].equals("job") && args[1].matches("[0-9a-f]{16}");
        String ok = job ? "JOB_OK " + args[1] + " " : "";
        String fail = job ? "JOB_FAIL " + args[1] + " " : "";
        String[] command = job ? Arrays.copyOfRange(args, 2, args.length) : args;
        if (pending != null || archive == null || globalArchive == null) {
            notifyFailure(source, notifyPlayer, fail + "MachineState busy");
            return 0;
        }
        final String targetPlayer = notifyPlayer;
        pending = () -> {
            try {
                String result = run(source, command);
                notifySuccess(source, targetPlayer, ok + result);
            } catch (Exception e) {
                LOG.error("Command failed", e);
                notifyFailure(source, targetPlayer, fail + errorMessage(e));
            }
        };
        return 1;
    }

    private static void notifySuccess(CommandSourceStack source, String playerName, String message) {
        Component msg = Component.literal("[MachineState] " + message);
        source.sendSuccess(() -> msg, false);
        if (playerName != null) {
            ServerPlayer sp = source.getServer().getPlayerList().getPlayerByName(playerName);
            if (sp != null) sp.sendSystemMessage(msg.copy().withStyle(ChatFormatting.GREEN));
        }
    }

    private static String errorMessage(Throwable e) {
        return e.getMessage() != null ? e.getMessage() : e.toString();
    }

    private static void notifyFailure(CommandSourceStack source, String playerName, String message) {
        Component msg = Component.literal("[MachineState] " + (message != null ? message : "Unknown error"));
        source.sendFailure(msg);
        if (playerName != null) {
            ServerPlayer sp = source.getServer().getPlayerList().getPlayerByName(playerName);
            if (sp != null) sp.sendSystemMessage(msg.copy().withStyle(ChatFormatting.RED));
        }
    }

    private String run(CommandSourceStack source, String[] a) throws Exception {
        var w = source.getLevel();
        boolean automatic = a[0].equals("auto");
        if (automatic) {
            if (a.length < 3 || !java.util.Set.of("make", "pmake", "rback", "gback", "rdel", "gdel", "rdelmany", "gdelmany").contains(a[1]))
                throw new IllegalArgumentException(USAGE);
            a = Arrays.copyOfRange(a, 1, a.length);
        }
        Archive regionStore = automatic ? autoRegions : archive;
        GlobalArchive globalStore = automatic ? autoGlobals : globalArchive;
        if (a[0].equals("selection") && a.length == 2) {
            var player = source.getServer().getPlayerList().getPlayerByName(a[1]);
            if (player == null) throw new IllegalStateException("玩家不在线");
            Region r = selection.buildRegion(player);
            return "selection " + player.level().dimension().identifier() + " " + r.lo().getX()
                    + " " + r.lo().getZ() + " " + r.hi().getX() + " " + r.hi().getZ();
        }
        if ((a[0].equals("gdelmany") || a[0].equals("rdelmany")) && a.length >= 2) {
            var selected = new java.util.LinkedHashMap<String, Long>();
            for (int i = 1; i < a.length; i++) {
                String[] pair = a[i].split(":", -1);
                if (pair.length != 2 || !pair[0].matches("[a-zA-Z0-9_-]{1,48}")
                        || selected.put(pair[0], Long.parseLong(pair[1])) != null)
                    throw new IllegalArgumentException("无效批量删除参数");
            }
            if (a[0].equals("gdelmany")) return globalStore.deleteMany(selected);
            regionStore.deleteMany(selected);
            return "deleted region " + selected.size();
        }
        if (a[0].equals("listu") && a.length == 1)
            return "undo region=" + archive.undo.names() + " global=" + globalArchive.undo.names();
        if (a[0].equals("list") && a.length == 1) {
            String regionList = archive.names().toString();
            if (globalArchive.names().isEmpty()) return regionList;
            return "region=" + regionList + " global=" + globalArchive.names();
        }
        if (a.length < 2) throw new IllegalArgumentException(USAGE);
        String id = a[1];
        if (a[0].equals("save") && a.length == 8) {
            int[] p = Arrays.stream(a, 2, 8).mapToInt(Integer::parseInt).toArray();
            var r = new Region(new BlockPos(Math.min(p[0], p[3]), Math.min(p[1], p[4]), Math.min(p[2], p[5])),
                               new BlockPos(Math.max(p[0], p[3]), Math.max(p[1], p[4]), Math.max(p[2], p[5])));
            long start = System.nanoTime();
            var entry = archive.write(id, Snapshot.capture(w, r), w.getGameTime());
            return "saved " + id + " tick=" + entry.tick() + " blocks=" + r.volume() + " ms=" + (System.nanoTime() - start) / 1000000;
        }
        if (a[0].equals("pmake") && a.length == 6) {
            int x1 = Integer.parseInt(a[2]);
            int z1 = Integer.parseInt(a[3]);
            int x2 = Integer.parseInt(a[4]);
            int z2 = Integer.parseInt(a[5]);
            var r = new Region(new BlockPos(Math.min(x1, x2), w.getMinY(), Math.min(z1, z2)),
                               new BlockPos(Math.max(x1, x2), w.getMaxY(), Math.max(z1, z2)));
            long start = System.nanoTime();
            var entry = regionStore.write(id, Snapshot.capture(w, r), w.getGameTime());
            return "saved " + id + " dim=" + w.dimension().identifier()
                    + " xz=(" + Math.min(x1, x2) + "," + Math.min(z1, z2) + ")->(" + Math.max(x1, x2) + "," + Math.max(z1, z2) + ")"
                    + " tick=" + entry.tick() + " blocks=" + r.volume() + " ms=" + (System.nanoTime() - start) / 1000000;
        }
        if (a[0].equals("jmake") && a.length == 3) {
            String playerName = a[1];
            String backupId = a[2];
            ServerPlayer sp = source.getServer().getPlayerList().getPlayerByName(playerName);
            if (sp == null) throw new IllegalStateException("玩家不在线: " + playerName);
            ServerLevel playerWorld = sp.level();
            Region r = selection.buildRegion(sp);
            long start = System.nanoTime();
            var entry = archive.write(backupId, Snapshot.capture(playerWorld, r), playerWorld.getGameTime());
            return "saved " + backupId + " dim=" + playerWorld.dimension().identifier()
                    + " xz=(" + r.lo().getX() + "," + r.lo().getZ() + ")->(" + r.hi().getX() + "," + r.hi().getZ() + ")"
                    + " tick=" + entry.tick() + " blocks=" + r.volume() + " ms=" + (System.nanoTime() - start) / 1000000;
        }
        if (a[0].equals("make") && a.length == 2) {
            return globalStore.backup(source.getServer(), id);
        }
        boolean isUndo = a[0].equals("uback") || a[0].equals("udel");
        if (isUndo && a.length == 2 && globalArchive.undo.names().contains(id)) {
            if (archive.undo.entry(id) != null) throw new IllegalStateException("Undo 名称冲突: " + id);
            return a[0].equals("uback") ? globalArchive.undo.restore(source.getServer(), id)
                    : globalArchive.undo.delete(id);
        }
        Archive regions = isUndo ? archive.undo : regionStore;
        if ((a[0].equals("rback") || a[0].equals("uback")) && a.length == 2) {
            Archive.Entry entry = regions.entry(id);
            if (entry == null) throw new IllegalStateException("不存在区域备份或 Undo: " + id);
            String dimStr = Archive.cleanDim(entry.dimension());
            ResourceKey<Level> dimKey = ResourceKey.create(Registries.DIMENSION, Identifier.parse(dimStr));
            ServerLevel targetWorld = source.getServer().getLevel(dimKey);
            if (targetWorld == null) throw new IllegalStateException("维度不可用: " + dimStr);
            long start = System.nanoTime();
            String undo = regions.restore(targetWorld, id);
            return "restored region " + id + " dim=" + dimStr + " undo=" + undo + " ms=" + (System.nanoTime() - start) / 1000000;
        }
        if (a[0].equals("gback") && a.length == 2) {
            return globalStore.restore(source.getServer(), id);
        }
        if ((a[0].equals("rdel") || a[0].equals("udel")) && a.length == 2) {
            regions.delete(id);
            return "deleted region " + id;
        }
        if (a[0].equals("gdel") && a.length == 2) {
            return globalStore.delete(id);
        }
        if (a[0].equals("aflush") && a.length == 2) {
            if (!id.matches("[a-zA-Z0-9_-]{1,64}")) {
                throw new IllegalArgumentException("Invalid flush token: " + id);
            }
            var server = source.getServer();
            server.setAutoSave(false);
            boolean ok = server.saveEverything(true, true, true);
            if (!ok) {
                server.setAutoSave(true);
                throw new IllegalStateException("AFLUSH_FAIL token=" + id + " saveEverything returned false");
            }
            Path worldDir = server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
            long tick = server.overworld().getGameTime();
            return "AFLUSH_OK token=" + id + " tick=" + tick + " world=" + worldDir;
        }
        if (a[0].equals("inspect") && a.length == 2) {
            var snap = archive.read(id);
            snap.check(w, Snapshot.capture(w, snap.area()));
            return id + " " + w.dimension() + " " + snap.area() + " bots=" + snap.list("bots").size()
                + " events=" + snap.list("events").size() + " | No automatic boundary detection";
        }
        if (a[0].equals("restore") && a.length == 3 && "CONFIRM".equals(a[2])) {
            if (!Boolean.getBoolean("machinestate.experimental"))
                throw new IllegalStateException("Enable -Dmachinestate.experimental=true on an isolated test copy");
            return "restored " + id + " undo=" + archive.restore(w, id);
        }
        throw new IllegalArgumentException(USAGE);
    }
}
