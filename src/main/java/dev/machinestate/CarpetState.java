package dev.machinestate;

import com.mojang.authlib.GameProfile;
import java.lang.reflect.Field;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.*;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.*;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;

/** Adapter for Carpet 1.4.194 EntityPlayerMPFake and action pack, including synchronous respawn of killed bots. */
final class CarpetState {
    private static final String FAKE_CLASS = "carpet.patches.EntityPlayerMPFake";

    private static Field field(Object o, String key) throws ReflectiveOperationException {
        Field f = o.getClass().getDeclaredField(key);
        f.setAccessible(true);
        return f;
    }

    static boolean isFakePlayer(ServerPlayer p) {
        return p != null && p.getClass().getName().equals(FAKE_CLASS);
    }

    static boolean isNonShadowFake(ServerPlayer p) {
        if (!isFakePlayer(p)) return false;
        try {
            return !field(p, "isAShadow").getBoolean(p);
        } catch (ReflectiveOperationException e) {
            return false;
        }
    }

    private static Object pack(ServerPlayer p) throws Exception {
        if (!isFakePlayer(p) ||
            field(p, "isAShadow").getBoolean(p) || p.isUsingItem() || p.containerMenu != p.inventoryMenu || !p.isAlive())
            throw new IllegalStateException("Only idle-hand non-shadow Carpet bots allowed: " + p.getName().getString());
        return p.getClass().getMethod("getActionPack").invoke(p);
    }

    private static final String[] INPUT = {"blockHitDelay", "isHittingBlock", "curBlockDamageMP", "sneaking", "sprinting", "forward", "strafing", "itemUseCooldown"};
    private static final String[] ACTION = {"done", "limit", "interval", "offset", "count", "next", "isContinuous"};

    static boolean realTicks() throws ReflectiveOperationException {
        if (!net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("carpet-tis-addition")) return false;
        return Class.forName("carpettisaddition.CarpetTISAdditionSettings")
            .getField("fakePlayerTicksLikeRealPlayer").getBoolean(null);
    }

    private static void encode(CompoundTag tag, Object obj, String... names) throws Exception {
        for (String k : names) {
            Object value = field(obj, k).get(obj);
            if (value instanceof Integer v) tag.putInt(k, v);
            else if (value instanceof Boolean v) tag.putBoolean(k, v);
            else if (value instanceof Float v) tag.putFloat(k, v);
            else throw new IllegalStateException("Unsupported Carpet field " + k);
        }
    }

    private static void decode(CompoundTag tag, Object obj, String... names) throws Exception {
        for (String k : names) {
            Field f = field(obj, k);
            if (f.getType() == int.class) f.setInt(obj, Snapshot.num(tag, k));
            else if (f.getType() == boolean.class) f.setBoolean(obj, tag.getBoolean(k).orElseThrow());
            else if (f.getType() == float.class) f.setFloat(obj, tag.getFloat(k).orElseThrow());
        }
    }

    static CompoundTag capture(ServerPlayer p) throws Exception {
        var pack = pack(p);
        CompoundTag n = new CompoundTag();
        n.putString("uuid", p.getUUID().toString());
        n.putString("name", p.getScoreboardName());
        n.putBoolean("realTicks", realTicks());
        n.putDouble("x", p.getX()); n.putDouble("y", p.getY()); n.putDouble("z", p.getZ());
        n.putFloat("yaw", p.getYRot()); n.putFloat("pitch", p.getXRot());
        var v = p.getDeltaMovement();
        n.putDouble("vx", v.x); n.putDouble("vy", v.y); n.putDouble("vz", v.z);
        n.putBoolean("ground", p.onGround());
        Entity vehicle = p.getVehicle();
        if (vehicle != null && !vehicle.isRemoved()) {
            n.putString("vehicle", vehicle.getUUID().toString());
        }
        n.putString("mode", p.gameMode.getGameModeForPlayer().name());
        var inv = p.getInventory();
        n.putInt("slot", inv.getSelectedSlot());
        var ops = p.registryAccess().createSerializationContext(NbtOps.INSTANCE);
        for (int i = 0; i < inv.getContainerSize(); i++)
            if (!inv.getItem(i).isEmpty()) n.put("i" + i, ItemStack.CODEC.encodeStart(ops, inv.getItem(i)).getOrThrow());
        encode(n, pack, INPUT);
        var pos = (BlockPos) field(pack, "currentBlock").get(pack);
        if (pos != null) n.putLong("target", pos.asLong());
        ListTag actions = new ListTag();
        for (var e : ((Map<?, ?>) field(pack, "actions").get(pack)).entrySet()) {
            CompoundTag t = new CompoundTag();
            t.putString("type", ((Enum<?>) e.getKey()).name());
            encode(t, e.getValue(), ACTION);
            actions.add(t);
        }
        n.put("actions", actions);
        return n;
    }

    private static ServerPlayer spawnFake(MinecraftServer server, ServerLevel w, UUID uuid, String name,
                                          double x, double y, double z, float yaw, float pitch, GameType mode) throws Exception {
        String botName = (name != null && !name.isEmpty()) ? name : ("ms_bot_" + uuid.toString().substring(0, 8));
        GameProfile profile = new GameProfile(uuid, botName);
        ClientInformation clientInfo = ClientInformation.createDefault();
        Class<?> fakeClass = Class.forName(FAKE_CLASS);
        ServerPlayer p = (ServerPlayer) fakeClass
                .getMethod("respawnFake", MinecraftServer.class, ServerLevel.class, GameProfile.class, ClientInformation.class)
                .invoke(null, server, w, profile, clientInfo);
        fakeClass.getField("fixStartingPosition").set(p, (Runnable) () -> p.snapTo(x, y, z, yaw, pitch));
        Object conn = Class.forName("carpet.patches.FakeClientConnection")
                .getConstructor(PacketFlow.class)
                .newInstance(PacketFlow.SERVERBOUND);
        server.getPlayerList().placeNewPlayer((Connection) conn, p, new CommonListenerCookie(profile, 0, clientInfo, false));
        p.teleportTo(w, x, y, z, Set.of(), yaw, pitch, true);
        p.setHealth(20.0f);
        var stepAttr = p.getAttribute(Attributes.STEP_HEIGHT);
        if (stepAttr != null) stepAttr.setBaseValue(0.6000000238418579);
        p.gameMode.changeGameModeForPlayer(mode);
        MachineState.LOG.info("Respawned Carpet bot {} ({}) for snapshot restore", botName, uuid);
        return p;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    static void restore(ServerLevel w, CompoundTag n) throws Exception {
        MinecraftServer server = w.getServer();
        UUID uuid = UUID.fromString(n.getString("uuid").orElseThrow());
        String savedName = n.getStringOr("name", "");
        double x = n.getDouble("x").orElseThrow();
        double y = n.getDouble("y").orElseThrow();
        double z = n.getDouble("z").orElseThrow();
        float yaw = n.getFloat("yaw").orElseThrow();
        float pitch = n.getFloat("pitch").orElseThrow();
        GameType mode = GameType.valueOf(n.getString("mode").orElseThrow());

        ServerPlayer p = server.getPlayerList().getPlayer(uuid);
        if (p == null && !savedName.isEmpty()) {
            ServerPlayer byName = server.getPlayerList().getPlayerByName(savedName);
            if (byName != null) {
                if (!isFakePlayer(byName)) {
                    throw new IllegalStateException("真人玩家与备份假人重名，无法恢复假人: " + savedName);
                }
                p = byName;
            }
        }
        UUID savedVehicleUuid = null;
        String vehicleStr = n.getStringOr("vehicle", "");
        if (!vehicleStr.isEmpty()) {
            savedVehicleUuid = UUID.fromString(vehicleStr);
        }

        if (p == null) {
            p = spawnFake(server, w, uuid, savedName, x, y, z, yaw, pitch, mode);
        } else {
            if (!isNonShadowFake(p)) {
                throw new IllegalStateException("Cannot overwrite non-bot or shadow player: " + p.getName().getString());
            }
            if (p.isUsingItem()) p.stopUsingItem();
            if (p.containerMenu != p.inventoryMenu) p.closeContainer();
            if (p.isPassenger()) {
                Entity curVehicle = p.getVehicle();
                if (savedVehicleUuid == null || curVehicle == null || !savedVehicleUuid.equals(curVehicle.getUUID()) || p.level() != w) {
                    p.stopRiding();
                }
            }
            if (p.level() != w) {
                p.teleportTo(w, x, y, z, Set.of(), yaw, pitch, true);
            }
            if (p.gameMode.getGameModeForPlayer() != mode) {
                p.gameMode.changeGameModeForPlayer(mode);
            }
        }

        var pack = pack(p);
        var inv = p.getInventory();
        var ops = p.registryAccess().createSerializationContext(NbtOps.INSTANCE);
        for (int i = 0; i < inv.getContainerSize(); i++)
            inv.setItem(i, n.contains("i" + i) ? ItemStack.CODEC.parse(ops, n.get("i" + i)).getOrThrow() : ItemStack.EMPTY);
        inv.setSelectedSlot(Snapshot.num(n, "slot"));
        if (savedVehicleUuid != null) {
            attachVehicle(w, p, savedVehicleUuid);
        }
        p.snapTo(x, y, z, yaw, pitch);
        p.setDeltaMovement(n.getDouble("vx").orElseThrow(), n.getDouble("vy").orElseThrow(), n.getDouble("vz").orElseThrow());
        p.setOnGround(n.getBoolean("ground").orElseThrow());
        decode(n, pack, INPUT);
        p.setShiftKeyDown(n.getBoolean("sneaking").orElseThrow());
        p.setSprinting(n.getBoolean("sprinting").orElseThrow());
        field(pack, "currentBlock").set(pack, n.getLong("target").map(BlockPos::of).orElse(null));
        Map actions = (Map) field(pack, "actions").get(pack);
        var ctor = Class.forName("carpet.helpers.EntityPlayerActionPack$Action").getDeclaredConstructor(int.class, int.class, int.class, boolean.class);
        ctor.setAccessible(true);
        Class type = Class.forName("carpet.helpers.EntityPlayerActionPack$ActionType");
        actions.clear();
        for (var t : n.getList("actions").orElseThrow().compoundStream().toList()) {
            Object a = ctor.newInstance(Snapshot.num(t, "limit"), Snapshot.num(t, "interval"), Snapshot.num(t, "offset"), t.getBoolean("isContinuous").orElseThrow());
            decode(t, a, "done", "count", "next");
            actions.put(Enum.valueOf(type, t.getString("type").orElseThrow()), a);
        }
    }

    static void attachVehicle(ServerLevel w, ServerPlayer p, UUID vehicleUuid) {
        Entity cur = p.getVehicle();
        if (cur != null && !cur.isRemoved() && vehicleUuid.equals(cur.getUUID()) && cur.level() == w) {
            return;
        }
        Entity vehicle = w.getEntity(vehicleUuid);
        if (vehicle != null && !vehicle.isRemoved() && vehicle.level() == w) {
            p.startRiding(vehicle, true, false);
        } else {
            MachineState.LOG.warn("Saved vehicle {} for bot {} not found in {}", vehicleUuid, p.getScoreboardName(), w.dimension().identifier());
        }
    }

    static void reattachVehicle(ServerLevel w, CompoundTag n) {
        String vehicleStr = n.getStringOr("vehicle", "");
        if (vehicleStr.isEmpty()) return;
        UUID vehicleUuid = UUID.fromString(vehicleStr);
        MinecraftServer server = w.getServer();
        ServerPlayer p = null;
        String uuidStr = n.getStringOr("uuid", "");
        if (!uuidStr.isEmpty()) p = server.getPlayerList().getPlayer(UUID.fromString(uuidStr));
        if (p == null) {
            String name = n.getStringOr("name", "");
            if (!name.isEmpty()) p = server.getPlayerList().getPlayerByName(name);
        }
        if (p == null || !isNonShadowFake(p) || p.level() != w) return;
        attachVehicle(w, p, vehicleUuid);
        p.snapTo(n.getDoubleOr("x", p.getX()), n.getDoubleOr("y", p.getY()), n.getDoubleOr("z", p.getZ()),
                n.getFloatOr("yaw", p.getYRot()), n.getFloatOr("pitch", p.getXRot()));
        p.setDeltaMovement(n.getDoubleOr("vx", 0), n.getDoubleOr("vy", 0), n.getDoubleOr("vz", 0));
        p.setOnGround(n.getBooleanOr("ground", p.onGround()));
    }
}
