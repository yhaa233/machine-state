package dev.machinestate;

import java.nio.file.*;
import net.minecraft.core.*;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.*;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.*;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.entity.vehicle.boat.ChestBoat;
import net.minecraft.world.entity.vehicle.minecart.MinecartChest;
import net.minecraft.world.entity.vehicle.minecart.MinecartHopper;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import static dev.machinestate.MachineState.LOG;

/** Only registered by the explicit development test run. */
final class Bench {
    int t=-1;
    boolean waiting=false;
    boolean checkedArchives=false;
    private GlobalArchive cold;
    private final BlockPos coldMark = new BlockPos(40 * 16 + 2, 80, 40 * 16 + 2);

    private boolean checkReload(MinecraftServer server, ServerLevel w) throws Exception {
        if (cold == null) {
            if (!w.areEntitiesActuallyLoadedAndTicking(new net.minecraft.world.level.ChunkPos(40, 40))) return false;
            cold = new GlobalArchive(Files.createTempDirectory(Path.of("test-snapshots"), "cold-probe-"));
            w.setBlock(coldMark, Blocks.GOLD_BLOCK.defaultBlockState(), Snapshot.QUIET);
            cold.backup(server, "before_unload");
            w.setBlock(coldMark, Blocks.DIAMOND_BLOCK.defaultBlockState(), Snapshot.QUIET);
            w.setChunkForced(40, 40, false);
            return false;
        }
        if (w.getChunkSource().getChunkNow(40, 40) != null || w.areEntitiesLoaded(net.minecraft.world.level.ChunkPos.asLong(40, 40))) {
            require(server.getTickCount() < 300, "cold chunk did not unload");
            return false;
        }
        cold.restore(server, "before_unload");
        require(w.getBlockState(coldMark).is(Blocks.GOLD_BLOCK), "cold restore");
        cold.undo.restore(server, cold.undo.names().iterator().next());
        require(w.getBlockState(coldMark).is(Blocks.DIAMOND_BLOCK), "cold undo");
        note("unloaded target chunk reload + global undo passed");
        return true;
    }

    // Give the final chunk a valid content hash but unusable bot state, causing a failure after block writes.
    private void checkFailedInstall(MinecraftServer server, ServerLevel w, GlobalArchive globals, Path base,
                                    BlockPos mark) throws Exception {
        Path manifestPath = base.resolve("global/manifests/broken.nbt.gz");
        CompoundTag manifest = NbtIo.readCompressed(manifestPath, NbtAccounter.create(16L << 20));
        CompoundTag row = manifest.getListOrEmpty("chunks").compoundStream().toList().getLast();
        String old = row.getString("hash").orElseThrow();
        Path pool = base.resolve("global/blobs");
        var blob = NbtIo.readCompressed(pool.resolve(old.substring(0, 2)).resolve(old + ".nbt.gz"), NbtAccounter.create(64L << 20));
        blob.getCompound("runtime").orElseThrow().getListOrEmpty("bots").add(new CompoundTag());
        var bytes = new java.io.ByteArrayOutputStream();
        NbtIo.write(blob, new java.io.DataOutputStream(bytes));
        String hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()));
        Path file = Files.createDirectories(pool.resolve(hash.substring(0, 2))).resolve(hash + ".nbt.gz");
        NbtIo.writeCompressed(blob, file);
        row.putString("hash", hash);
        NbtIo.writeCompressed(manifest, manifestPath);
        w.setBlock(mark, Blocks.EMERALD_BLOCK.defaultBlockState(), Snapshot.QUIET);
        try { globals.restore(server, "broken"); throw new AssertionError("accepted bad bot"); }
        catch (java.io.IOException expected) {
            require(expected.getMessage().contains("已回填保护快照") && w.getBlockState(mark).is(Blocks.EMERALD_BLOCK),
                    "failed install rollback: " + expected);
        }
        Files.write(file, new byte[]{0});
        note("mid-restore global failure automatically rolled back");
    }

    private boolean checkArchives(MinecraftServer server, ServerLevel w) throws Exception {
        if (!checkReload(server, w)) return false;
        // Run before any player (including the Carpet bot) joins. Cover both forced and border chunks.
        var targets = GlobalArchive.loadedTargets(server);
        var border = targets.stream().filter(e -> e.getKey() == w
                && !w.areEntitiesActuallyLoadedAndTicking(e.getValue().getPos())
                && w.areEntitiesLoaded(e.getValue().getPos().toLong()))
                .findFirst().orElse(null);
        if (border == null || targets.stream().noneMatch(e -> e.getKey() == w
                && e.getValue().getPos().x == 1 && e.getValue().getPos().z == 1)) return false;
        var weak = border.getValue().getPos().getBlockAt(3, 80, 3);
        var forced = new BlockPos(23, 80, 17);
        var base = Files.createTempDirectory(Path.of("test-snapshots"), "undo-probe-");
        var globals = new GlobalArchive(base);
        var automated = new GlobalArchive(base.resolve("auto"), globals.undo);
        automated.backup(server, "same");
        require(automated.names().contains("same") && globals.names().isEmpty(), "auto leaked into manual global");
        automated.delete("same");
        require(server.getPlayerList().getPlayers().isEmpty(), "expected no players");
        for (var pos : java.util.List.of(weak, forced)) w.setBlock(pos, Blocks.GOLD_BLOCK.defaultBlockState(), Snapshot.QUIET);
        w.scheduleTick(weak, Blocks.GOLD_BLOCK, 100);
        globals.backup(server, "empty_server");
        w.getBlockTicks().clearArea(new Region(weak, weak).box());
        for (var pos : java.util.List.of(weak, forced)) w.setBlock(pos, Blocks.DIAMOND_BLOCK.defaultBlockState(), Snapshot.QUIET);
        globals.restore(server, "empty_server");
        require(globals.names().size() == 1 && globals.undo.names().size() == 1, "global undo not isolated");
        String id = globals.undo.names().iterator().next();
        for (var pos : java.util.List.of(weak, forced)) require(w.getBlockState(pos).is(Blocks.GOLD_BLOCK), "missed global chunk " + pos);
        require(w.getBlockTicks().hasScheduledTick(weak, Blocks.GOLD_BLOCK), "missing weak scheduled tick");
        globals = new GlobalArchive(base);
        globals.delete("empty_server");
        globals.undo.restore(server, id);
        for (var pos : java.util.List.of(weak, forced)) require(w.getBlockState(pos).is(Blocks.DIAMOND_BLOCK), "global undo mismatch " + pos);
        require(!w.getBlockTicks().hasScheduledTick(weak, Blocks.GOLD_BLOCK), "weak tick survived undo");
        globals.undo.delete(id);
        require(globals.undo.names().size() == 1, "undo of global undo missing");
        globals.backup(server, "broken");
        checkFailedInstall(server, w, globals, base, forced);
        w.setBlock(forced, Blocks.DIAMOND_BLOCK.defaultBlockState(), Snapshot.QUIET);
        try { globals.restore(server, "broken"); throw new AssertionError("accepted broken blob"); }
        catch (java.io.IOException expected) { require(globals.undo.names().size() == 2, "wrote undo before preflight"); }
        require(Snapshot.capture(w, new Region(weak, weak)).area().contains(weak), "weak region not captured");
        var regionDir = base.resolve("region");
        var regions = new Archive(regionDir, true);
        regions.write("undo-manual", Snapshot.capture(w, new Region(forced, forced)), w.getGameTime());
        w.setBlock(forced, Blocks.STONE.defaultBlockState(), Snapshot.QUIET);
        var automatic = new Archive(base.resolve("auto/region"), true, regions.undo);
        var a1 = automatic.write("undo-manual", Snapshot.capture(w, new Region(forced, forced)), w.getGameTime());
        var a2 = automatic.write("second", Snapshot.capture(w, new Region(forced, forced)), w.getGameTime());
        try {
            automatic.deleteMany(java.util.Map.of("undo-manual", a1.createdAt(), "second", a2.createdAt() + 1));
            throw new AssertionError("accepted stale range");
        } catch (java.io.IOException expected) { require(automatic.names().size() == 2, "partial stale delete"); }
        automatic.deleteMany(java.util.Map.of("undo-manual", a1.createdAt(), "second", a2.createdAt()));
        require(automatic.names().isEmpty() && Files.exists(regions.entry("undo-manual").path()), "manual file affected");
        note("auto/manual isolation + guarded batch delete passed");
        var uid = regions.restore(w, "undo-manual");
        require(regions.names().size() == 1 && regions.undo.names().contains(uid), "region undo not isolated");
        Files.move(regions.undo.entry(uid).path(), regionDir.resolve("snapshots").resolve(uid + ".nbt.gz"));
        regions = new Archive(regionDir, true);
        require(regions.names().equals(java.util.Set.of("undo-manual")) && regions.undo.entry(uid) != null, "legacy undo migration");
        regions.undo.restore(w, uid);
        require(w.getBlockState(forced).is(Blocks.STONE) && regions.undo.names().size() == 2, "regional undo of undo");
        for (var pos : java.util.List.of(weak, forced)) w.setBlock(pos, Blocks.AIR.defaultBlockState(), Snapshot.QUIET);
        note("no-player global + weak border + global undo/reload/GC + corrupt blob rejection + region undo migration passed");
        return true;
    }
    Archive disk=new Archive(Path.of("test-snapshots"));
    java.util.List<Snapshot> bs=new java.util.ArrayList<>(),es=new java.util.ArrayList<>();

    final Region rig=new Region(new BlockPos(0,57,0),new BlockPos(15,76,47));
    final Region lane=new Region(new BlockPos(32,-32,0),new BlockPos(47,135,63));
    void paste(ServerLevel w,String name,int ox,int oy,int oz) throws Exception {
        var n=NbtIo.readCompressed(Path.of(name+".nbt"),NbtAccounter.create(16<<20));
        var registry=w.registryAccess().lookupOrThrow(Registries.BLOCK);
        var palette=n.getListOrEmpty("palette").compoundStream().map(tag->NbtUtils.readBlockState(registry,tag)).toList();
        int[] rows=n.getIntArray("rows").orElseThrow();
        for(int i=0;i<rows.length;i+=4) {
            BlockPos p=new BlockPos(ox+rows[i],oy+rows[i+1],oz+rows[i+2]);
            if((name.equals("bed")?rig:lane).contains(p) && (!name.equals("ilm") || rows[i]<12 && rows[i+1]>=75 && rows[i+1]<=85 && !(rows[i+1]==85 && rows[i+2]==1))) w.setBlock(p,palette.get(rows[i+3]),Snapshot.QUIET);
        }
    }
    static java.util.Map<String,Integer> items(Snapshot s) {
        var counts=new java.util.TreeMap<String,Integer>();
        for(var e:s.list("entities")) {
            if(!"minecraft:item".equals(e.getStringOr("id",""))) throw new IllegalStateException("unexpected non-item");
            var item=e.getCompound("Item").orElseThrow().copy();
            int count=item.getIntOr("count",1);item.remove("count");
            counts.merge(item.toString(),count,Integer::sum);
        }
        return counts;
    }
    private final java.util.Set<String> original=new java.util.HashSet<>();
    private final int[] checkpoints={16,19,25};
    private static final int WINDOW=150;
    private static final int LAST=25+WINDOW;
    private int rawBed,rawLane,levers,priorLever=-1;
    private final StringBuilder report=new StringBuilder();
    private static void require(boolean ok,String what) {
        if(!ok) throw new AssertionError(what);
    }
    // Old TNT and both minecarts must agree exactly. New TNT gets randomized launch
    // velocity/UUID. Compare its fuse, age and count in each lane on every tick.
    private java.util.List<String> tntTrace(Snapshot s) {
        var trace=new java.util.ArrayList<String>();
        for(var e:s.list("entities")) {
            if(e.getStringOr("id","").equals("minecraft:tnt") && !original.contains(e.get("UUID").toString())) {
                var x=e.getListOrEmpty("Pos").getDoubleOr(0,0);
                trace.add((x<39?"L":"R")+":"+e.get("fuse")+":"+e.get("msAge"));
            } else trace.add(e.toString());
        }
        java.util.Collections.sort(trace);return trace;
    }
    private void note(String s) { LOG.info("BENCH {}",s);report.append(s).append(System.lineSeparator()); }
    private void testContainerEntities(ServerLevel w) throws Exception {
        Region box = new Region(new BlockPos(20, 68, 24), new BlockPos(26, 74, 30));
        // Scenario 1 (furnace array): backup with 1 empty hopper minecart, then spawn filled hopper/chest carts & chest boat and restore.
        var baseCart = new MinecartHopper(EntityType.HOPPER_MINECART, w);
        baseCart.setPos(22.5, 70.0, 26.5);
        w.addFreshEntity(baseCart);
        disk.write("cart_base", Snapshot.capture(w, box), w.getGameTime());

        for (int i = 0; i < 3; i++) {
            var hc = new MinecartHopper(EntityType.HOPPER_MINECART, w);
            hc.setPos(23.5 + i * 0.5, 70.0, 27.5);
            hc.setItem(0, new ItemStack(Items.STONE, 64));
            hc.setItem(1, new ItemStack(Items.COAL, 32));
            w.addFreshEntity(hc);
        }
        var cc = new MinecartChest(EntityType.CHEST_MINECART, w);
        cc.setPos(24.5, 70.0, 28.5);
        cc.setItem(0, new ItemStack(Items.COBBLESTONE, 64));
        w.addFreshEntity(cc);
        var cb = new ChestBoat(EntityType.OAK_CHEST_BOAT, w, () -> Items.OAK_CHEST_BOAT);
        cb.setPos(21.5, 70.0, 28.5);
        cb.setItem(0, new ItemStack(Items.OAK_PLANKS, 64));
        w.addFreshEntity(cb);

        disk.restore(w, "cart_base");
        Snapshot afterBase = Snapshot.capture(w, box);
        require(afterBase.list("entities").size() == 1, "expected 1 entity after discarding filled container vehicles, got " + afterBase.list("entities").size());

        // Scenario 2 (escaped minecart): backup with a filled hopper minecart, move it outside region, restore.
        var runner = new MinecartHopper(EntityType.HOPPER_MINECART, w);
        runner.setPos(25.5, 70.0, 27.5);
        runner.setItem(0, new ItemStack(Items.DIAMOND, 16));
        w.addFreshEntity(runner);
        var runnerUuid = runner.getUUID();
        disk.write("cart_escaped", Snapshot.capture(w, box), w.getGameTime());

        runner.setPos(28.5, 70.0, 27.5); // outside box (x=28 > 26), still inside forced chunk
        require(!box.contains(runner.blockPosition()), "runner should be outside box");
        disk.restore(w, "cart_escaped");

        Entity restoredRunner = w.getEntityInAnyDimension(runnerUuid);
        require(restoredRunner instanceof MinecartHopper mh && box.contains(mh.blockPosition())
                && mh.getItem(0).is(Items.DIAMOND) && mh.getItem(0).getCount() == 16,
                "escaped hopper minecart not restored properly");
        // Verify no items were dropped at the outside position when removing the escaped copy.
        int outsideItems = 0;
        for (Entity e : w.getAllEntities()) {
            if (!e.isRemoved() && e.blockPosition().distManhattan(new BlockPos(28, 70, 27)) <= 2
                    && e.getType() == EntityType.ITEM) {
                outsideItems++;
            }
        }
        require(outsideItems == 0, "escaped hopper minecart dropped items outside region: " + outsideItems);

        // Scenario 3 (active beacon): Levels is written by saveAdditional but ignored by loadAdditional.
        BlockPos beaconPos = new BlockPos(23, 70, 27);
        w.setBlock(beaconPos, Blocks.BEACON.defaultBlockState(), Snapshot.QUIET);
        var beacon = (net.minecraft.world.level.block.entity.BeaconBlockEntity) w.getBlockEntity(beaconPos);
        require(beacon != null, "beacon BE missing");
        beacon.levels = 4;
        disk.write("beacon_probe", Snapshot.capture(w, box), w.getGameTime());
        beacon.levels = 0;
        disk.restore(w, "beacon_probe");
        var restoredBeacon = (net.minecraft.world.level.block.entity.BeaconBlockEntity) w.getBlockEntity(beaconPos);
        require(restoredBeacon != null && restoredBeacon.levels == 4, "beacon levels not restored");
        w.removeBlockEntity(beaconPos);
        w.setBlock(beaconPos, Blocks.AIR.defaultBlockState(), Snapshot.QUIET);

        // Scenario 4 (Carpet bot riding minecart): restoring must keep bot seated in the restored minecart.
        var bot = w.getServer().getPlayerList().getPlayers().getFirst();
        var rideCart = new net.minecraft.world.entity.vehicle.minecart.Minecart(EntityType.MINECART, w);
        rideCart.setPos(23.5, 70.0, 27.5);
        w.addFreshEntity(rideCart);
        var rideCartUuid = rideCart.getUUID();
        bot.snapTo(23.5, 70.0, 27.5, 0, 0);
        require(bot.startRiding(rideCart, true, false), "bot failed to mount test minecart");
        disk.write("bot_riding_probe", Snapshot.capture(w, box), w.getGameTime());

        // Dismount bot & move away, then restore -> bot must be seated in the restored minecart again.
        bot.stopRiding();
        bot.snapTo(21.5, 70.0, 25.5, 90, 15);
        require(!bot.isPassenger(), "bot should be dismounted before restore");
        disk.restore(w, "bot_riding_probe");
        require(bot.isPassenger() && bot.getVehicle() != null && rideCartUuid.equals(bot.getVehicle().getUUID()),
                "bot was dismounted after restore!");

        // Also verify restoring a snapshot where bot was NOT riding dismounts the bot.
        bot.stopRiding();
        bot.snapTo(22.5, 70.0, 26.5, 0, 0);
        disk.write("bot_unmounted_probe", Snapshot.capture(w, box), w.getGameTime());
        Entity liveRideCart = w.getEntity(rideCartUuid);
        require(liveRideCart != null && bot.startRiding(liveRideCart, true, false), "bot failed to remount");
        disk.restore(w, "bot_unmounted_probe");
        require(!bot.isPassenger(), "bot should be dismounted when restoring unmounted snapshot");

        // Restore bot to original rig test position
        bot.snapTo(12.5, 64, 10.5, 0, 0);
        bot.setDeltaMovement(0, 0, 0);
        bot.setOnGround(true);

        // Clean up probe entities
        for (Entity e : java.util.List.copyOf(java.util.stream.StreamSupport.stream(w.getAllEntities().spliterator(), false).toList())) {
            if (!(e instanceof net.minecraft.server.level.ServerPlayer) && box.contains(e.blockPosition())) {
                Snapshot.discardQuietly(e);
            }
        }
        note("container-entity quiet discard + escaped-entity + active-beacon + bot-riding restore passed");
    }
    private void restore(ServerLevel w,int point) throws Exception {
        var laneBefore=Snapshot.capture(w,lane);
        disk.restore(w,"bed"+point);
        require(Archive.diff(laneBefore,Snapshot.capture(w,lane)).isEmpty(),"other rig changed");
        var bedBefore=Snapshot.capture(w,rig);
        disk.restore(w,"lane"+point);
        require(Archive.diff(bedBefore,Snapshot.capture(w,rig)).isEmpty(),"bed rig changed");
        original.clear();
        for(var e:disk.read("lane"+point).list("entities")) original.add(e.get("UUID").toString());
        rawBed=rawLane=levers=0;
        priorLever=Block.getId(w.getBlockState(new BlockPos(12,65,13)));
    }
    private int count(ServerLevel w,Region r,Block b) {
        int n=0;
        for(var p:r.positions()) if(w.getBlockState(p).is(b)) n++;
        return n;
    }
    void tick(MinecraftServer server) {
        try {
            ServerLevel w=server.overworld();
            if(server.getTickCount()>16000) throw new IllegalStateException("timeout");
            if(t==-1) {
                if(!Files.exists(Path.of("isolated-test.flag")) || !server.getPlayerList().getPlayers().isEmpty()
                        || !server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT)
                        .toAbsolutePath().normalize().getFileName().toString().startsWith("ms-bench-"))
                    throw new IllegalStateException("Not an isolated test");
                note("world="+server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT));
                for(var id:new String[]{"minecraft","carpet","carpet-tis-addition","fabricloader"})
                    net.fabricmc.loader.api.FabricLoader.getInstance().getModContainer(id).ifPresent(m->note(id+"="+m.getMetadata().getVersion()));
                if(Boolean.getBoolean("machinestate.realTicks")) {
                    var tis=Class.forName("carpettisaddition.CarpetTISAdditionSettings");
                    server.getCommands().performPrefixedCommand(server.createCommandSourceStack(),"carpet fakePlayerTicksLikeRealPlayer true");
                    require(tis.getField("fakePlayerTicksLikeRealPlayer").getBoolean(null),"rule not enabled");
                    note("fakePlayerTicksLikeRealPlayer=true");
                }
                for(int x=-1;x<=4;x++) for(int z=-1;z<=5;z++) w.setChunkForced(x,z,true);
                w.setChunkForced(40,40,true);
                t=0;
                return;
            }
            if(t==0) {
                try { rig.loaded(w); lane.loaded(w); } catch(IllegalStateException loading) { return; }
                if (!checkedArchives) {
                    checkedArchives = checkArchives(server, w);
                    return;
                }
                if(!waiting) {
                    w.setBlock(new BlockPos(12,63,10),Blocks.STONE.defaultBlockState(),Snapshot.QUIET);
                    server.getCommands().performPrefixedCommand(server.createCommandSourceStack(),"carpet allowSpawningOfflinePlayers true");
                    server.getCommands().performPrefixedCommand(server.createCommandSourceStack(),"player ms_test_bot spawn at 12.5 64 10.5");
                    waiting=true;return;
                }
                if(server.getPlayerList().getPlayers().isEmpty()) {
                    if(server.getTickCount()>400) throw new IllegalStateException("Bot timeout");
                    return;
                }
                server.getCommands().performPrefixedCommand(server.createCommandSourceStack(),"tick rate 200");
                for(var area:new Region[]{rig,lane}) {
                    w.getBlockTicks().clearArea(area.box()); w.getFluidTicks().clearArea(area.box()); w.clearBlockEvents(area.box());
                    for(var p:area.positions()) if(!w.getBlockState(p).isAir() && !p.equals(new BlockPos(12,63,10)))
                        throw new IllegalStateException("Requires empty flat world, found "+w.getBlockState(p)+" at "+p);
                }
                paste(w,"bed",4,64,6);
                for(int x=0;x<=15;x++) for(int z=0;z<=47;z++) w.setBlock(new BlockPos(x,58,z),Blocks.OBSIDIAN.defaultBlockState(),Snapshot.QUIET);
                for(int x=4;x<=10;x++) for(int z=6;z<=36;z++) w.setBlock(new BlockPos(x,63,z),Blocks.BEDROCK.defaultBlockState(),Snapshot.QUIET);
                paste(w,"ilm",34,40,24);
                for(int x:new int[]{36,42}) {
                    w.setBlock(new BlockPos(x,121,28),Blocks.AIR.defaultBlockState(),Snapshot.QUIET);
                    w.setBlock(new BlockPos(x,122,28),Blocks.TNT.defaultBlockState(),Snapshot.QUIET);
                    var cart=new net.minecraft.world.entity.vehicle.minecart.Minecart(net.minecraft.world.entity.EntityType.MINECART,w);
                    cart.setPos(x+0.5,124.0625,28.5);w.addFreshEntity(cart);
                    w.scheduleTick(new BlockPos(x+1,123,27),Blocks.OBSERVER,3);
                }
                w.setBlock(new BlockPos(5,73,37),Blocks.REDSTONE_BLOCK.defaultBlockState(),3);

                w.setBlock(new BlockPos(12,63,10),Blocks.STONE.defaultBlockState(),Snapshot.QUIET);
                var bot=server.getPlayerList().getPlayers().getFirst();
                bot.snapTo(12.5,64,10.5,0,0);
                w.setBlock(new BlockPos(12,65,14),Blocks.STONE.defaultBlockState(),Snapshot.QUIET);
                w.setBlock(new BlockPos(12,65,13),Blocks.LEVER.defaultBlockState(),Snapshot.QUIET);
            }

            // Exercise the same command queue an MCDR console uses, outside both machines.
            var mark=new BlockPos(23,70,17);
            if(t==3) {
                w.setBlock(mark,Blocks.GOLD_BLOCK.defaultBlockState(),Snapshot.QUIET);
                server.getCommands().performPrefixedCommand(server.createCommandSourceStack(),"execute in minecraft:overworld run mslive save probe 23 70 17 23 70 17");
            }
            if(t==5) {
                w.setBlock(mark,Blocks.DIAMOND_BLOCK.defaultBlockState(),Snapshot.QUIET);
                server.getCommands().performPrefixedCommand(server.createCommandSourceStack(),"execute in minecraft:overworld run mslive restore probe CONFIRM");
            }
            if(t==6) {
                require(w.getBlockState(mark).is(Blocks.GOLD_BLOCK),"console command failed");
                note("console save / restore passed");
                testContainerEntities(w);
                server.getCommands().performPrefixedCommand(server.createCommandSourceStack(),"player ms_test_bot use interval 4");
                server.getCommands().performPrefixedCommand(server.createCommandSourceStack(),"mslive aflush benchtok1");
            }
            if(t==7) {
                require(w.noSave,"aflush did not disable autosave");
                server.getCommands().performPrefixedCommand(server.createCommandSourceStack(),"mslive aresume benchtok1");
                require(!w.noSave,"aresume did not re-enable autosave");
                note("aflush / aresume passed");
            }
            if (t==8) server.getCommands().performPrefixedCommand(server.createCommandSourceStack(),
                    "mslive job 1234567890abcdef auto pmake area 23 17 23 17");
            if (t==9) {
                var autoCatalog = Files.readString(Path.of("machine-state/auto/region/catalog.json"));
                require(autoCatalog.contains("\"name\":\"area\"") && !Files.readString(Path.of("machine-state/region/catalog.json")).contains("\"name\":\"area\""), "auto command routed incorrectly");
                note("queued auto pmake passed");
            }
            if(t==2) w.setBlock(new BlockPos(5,73,37),Blocks.AIR.defaultBlockState(),3);

            if(t>=16 && t<=LAST) {
                Snapshot b=Snapshot.capture(w,rig),e=Snapshot.capture(w,lane);
                bs.add(b);es.add(e);
                for(int point:checkpoints) if(t==point) {
                    require(!e.list("be").isEmpty() && !b.list("be").isEmpty(),"not moving at "+t);
                    require(e.list("entities").size()>2,"missing TNT");
                    require(b.list("bots").size()==1 && b.list("bots").getFirst().getListOrEmpty("actions").size()==1,"missing bot action");
                    disk.write("bed"+t,b,w.getGameTime());
                    disk.write("lane"+t,e,w.getGameTime());
                    note("capture="+t+" bedrock="+count(w,rig,Blocks.BEDROCK)+" pistons="+b.list("be").size()+"/"+e.list("be").size()
                        +" tnt="+(e.list("entities").size()-2)+" actions="+b.list("bots").getFirst().get("actions"));
                }
                if(t==LAST) {
                    var broken=disk.write("integrity",b,w.getGameTime());
                    Files.write(broken.path(),new byte[]{0},StandardOpenOption.APPEND);
                    try {disk.restore(w,"integrity");throw new AssertionError("corrupt file accepted");}
                    catch(java.io.IOException good){require(good.getMessage().contains("checksum"),"wrong rejection");}
                    note("corrupt snapshot rejected before writes");
                    restore(w,checkpoints[0]);
                }
            } else if(t>LAST+checkpoints.length*WINDOW) {
                int elapsed=t-LAST-checkpoints.length*WINDOW;
                Snapshot expectFlight=es.get(elapsed);
                Snapshot flight=Snapshot.capture(w,lane);
                String d=Archive.diff(expectFlight,flight);
                require(d.isEmpty() || d.equals("entities") && tntTrace(expectFlight).equals(tntTrace(flight)),
                        "unselected flight changed at "+elapsed+" "+d);
                if(elapsed==16) {
                    disk.restore(w,"bed16");
                    require(Archive.diff(flight,Snapshot.capture(w,lane)).isEmpty(),"unselected flight modified");
                } else if(elapsed>16) {
                    var expected=bs.get(elapsed-16);
                    var drill=Snapshot.capture(w,rig);
                    var drillDiff=Archive.diff(expected,drill);
                    require(drillDiff.isEmpty() || drillDiff.equals("entities") && items(expected).equals(items(drill)),
                            "isolated restore changed drill at "+elapsed+" "+drillDiff);
                }
                if(elapsed==76) {
                    note("single-region rollback: drill rewound 16 ticks, unselected bombing units continued; 60 subsequent ticks matched");
                    note("PASS");
                    Files.writeString(Path.of("bench-result.txt"),report);
                    server.halt(false);
                }
            } else if(t>LAST) {
                int round=(t-LAST-1)/WINDOW;
                int delta=(t-LAST-1)%WINDOW+1;
                int point=checkpoints[round];
                int index=point+delta-16;
                for(int i=0;i<2;i++) {
                    var expected=(i==0?bs:es).get(index);
                    var actual=Snapshot.capture(w,expected.area());
                    String diff=Archive.diff(expected,actual);
                    if(diff.equals("entities") && i==0 && items(expected).equals(items(actual))) { rawBed++;diff=""; }
                    if(diff.equals("entities") && i==1 && tntTrace(expected).equals(tntTrace(actual))) { rawLane++;diff=""; }
                    if(!diff.isEmpty()) {
                        NbtIo.writeCompressed(expected.data(),Path.of("expected"+i+".nbt"));
                        NbtIo.writeCompressed(actual.data(),Path.of("actual"+i+".nbt"));
                        throw new AssertionError("diverged rig="+i+" point="+point+" delta="+delta+" fields="+diff);
                    }
                }
                int lever=Block.getId(w.getBlockState(new BlockPos(12,65,13)));
                if(priorLever!=lever) levers++;
                priorLever=lever;
                if(delta==WINDOW) {
                    int rock=count(w,rig,Blocks.BEDROCK);
                    int minZ=999,charges=0;
                    for(var e:w.getAllEntities()) if(lane.contains(e.blockPosition())) {
                        if(e instanceof PrimedTnt) charges++;
                        if(e instanceof net.minecraft.world.entity.vehicle.minecart.Minecart) minZ=Math.min(minZ,e.blockPosition().getZ());
                    }
                    note("replay="+point+" matched="+delta+" bedrock="+rock+" minCartZ="+minZ+" liveTnt="+charges+
                         " leverChanges="+levers+" rawItemDiffTicks="+rawBed+" rawNewTntDiffTicks="+rawLane);
                    require(rock<=205 && minZ>=43 && minZ<48 && charges>=12 && levers>=35,"no productive motion");
                    if(round+1<checkpoints.length) restore(w,checkpoints[round+1]);
                    else restore(w,16);
                }
            }
            ++t;
        } catch(Throwable e) {
            LOG.error("BENCH FAILED",e);server.halt(false);
        }
    }
}
