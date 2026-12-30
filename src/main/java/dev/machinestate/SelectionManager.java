package dev.machinestate;

import net.fabricmc.fabric.api.event.player.AttackBlockCallback;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Litematica-like server-side XZ selection tool (client-free).
 * Default wand item is slime_ball: left-click sets (x1, z1), right-click sets (x2, z2).
 * Renders a per-player particle wireframe and actionbar HUD without spawning any entities.
 */
final class SelectionManager {
    static final Item WAND = Items.SLIME_BALL;

    private static final DustParticleOptions COLOR_POS1 = new DustParticleOptions(0xFF3333, 1.35f);
    private static final DustParticleOptions COLOR_POS2 = new DustParticleOptions(0x3399FF, 1.35f);
    private static final DustParticleOptions COLOR_EDGE = new DustParticleOptions(0x33FFDD, 1.0f);
    private static final double MAX_RENDER_DIST_SQ = 64.0 * 64.0;
    private static final int MAX_PARTICLES_PER_TICK = 180;

    static final class Selection {
        boolean enabled = true;
        ResourceKey<Level> dimension;
        Integer x1, z1, y1;
        Integer x2, z2, y2;
        long lastAttackTick = Long.MIN_VALUE;
        long lastUseTick = Long.MIN_VALUE;

        boolean hasPos1() { return x1 != null && z1 != null; }
        boolean hasPos2() { return x2 != null && z2 != null; }
        boolean hasAny() { return hasPos1() || hasPos2(); }
        boolean isComplete() { return dimension != null && hasPos1() && hasPos2(); }

        void clearPoints() {
            dimension = null;
            x1 = z1 = y1 = null;
            x2 = z2 = y2 = null;
        }

        int minX() { return Math.min(x1, x2); }
        int maxX() { return Math.max(x1, x2); }
        int minZ() { return Math.min(z1, z2); }
        int maxZ() { return Math.max(z1, z2); }
    }

    private final Map<UUID, Selection> selections = new ConcurrentHashMap<>();

    void register() {
        AttackBlockCallback.EVENT.register((player, world, hand, pos, direction) -> {
            if (world.isClientSide() || hand != InteractionHand.MAIN_HAND || !(player instanceof ServerPlayer sp)) {
                return InteractionResult.PASS;
            }
            if (!isActiveWand(sp)) return InteractionResult.PASS;
            Selection sel = get(sp);
            long tick = sp.level().getGameTime();
            if (tick - sel.lastAttackTick >= 3 || sel.x1 == null || sel.x1 != pos.getX() || sel.z1 != pos.getZ()) {
                sel.lastAttackTick = tick;
                setPoint(sp, sel, true, pos);
            }
            return InteractionResult.SUCCESS;
        });

        PlayerBlockBreakEvents.BEFORE.register((world, player, pos, state, blockEntity) -> {
            if (world.isClientSide() || !(player instanceof ServerPlayer sp)) return true;
            return !isActiveWand(sp);
        });

        UseBlockCallback.EVENT.register((player, world, hand, hitResult) -> {
            if (world.isClientSide() || hand != InteractionHand.MAIN_HAND || !(player instanceof ServerPlayer sp)) {
                return InteractionResult.PASS;
            }
            if (!isActiveWand(sp)) return InteractionResult.PASS;
            Selection sel = get(sp);
            sel.lastUseTick = sp.level().getGameTime();
            setPoint(sp, sel, false, hitResult.getBlockPos());
            return InteractionResult.SUCCESS;
        });

        UseItemCallback.EVENT.register((player, world, hand) -> {
            if (world.isClientSide() || hand != InteractionHand.MAIN_HAND || !(player instanceof ServerPlayer sp)) {
                return InteractionResult.PASS;
            }
            if (!isActiveWand(sp)) return InteractionResult.PASS;
            Selection sel = get(sp);
            long tick = sp.level().getGameTime();
            if (sel.lastUseTick == tick) return InteractionResult.PASS;
            sel.lastUseTick = tick;
            HitResult hit = sp.pick(64.0, 0.0f, false);
            BlockPos target = (hit instanceof BlockHitResult bhr && hit.getType() == HitResult.Type.BLOCK)
                    ? bhr.getBlockPos()
                    : sp.blockPosition();
            setPoint(sp, sel, false, target);
            return InteractionResult.SUCCESS;
        });
    }

    void reset() {
        selections.clear();
    }

    Selection get(ServerPlayer player) {
        return selections.computeIfAbsent(player.getUUID(), id -> new Selection());
    }

    private boolean isActiveWand(ServerPlayer sp) {
        if (isFakePlayer(sp)) return false;
        Selection sel = selections.get(sp.getUUID());
        boolean enabled = (sel == null) || sel.enabled;
        return enabled && sp.getMainHandItem().is(WAND);
    }

    private static boolean isFakePlayer(ServerPlayer sp) {
        return sp.getClass().getName().equals("carpet.patches.EntityPlayerMPFake");
    }

    private void setPoint(ServerPlayer sp, Selection sel, boolean first, BlockPos pos) {
        ResourceKey<Level> dim = sp.level().dimension();
        if (sel.dimension != null && !sel.dimension.equals(dim)) {
            sel.clearPoints();
            sp.sendSystemMessage(Component.literal("[MachineState] 检测到切换维度，已自动清空旧选区。")
                    .withStyle(ChatFormatting.YELLOW));
        }
        sel.dimension = dim;
        if (first) {
            sel.x1 = pos.getX();
            sel.z1 = pos.getZ();
            sel.y1 = pos.getY();
        } else {
            sel.x2 = pos.getX();
            sel.z2 = pos.getZ();
            sel.y2 = pos.getY();
        }
        String label = first ? "点1" : "点2";
        ChatFormatting color = first ? ChatFormatting.RED : ChatFormatting.AQUA;
        sp.sendSystemMessage(Component.literal("[MachineState] 选区" + label + " 已设为 ("
                + pos.getX() + ", " + pos.getZ() + ") [" + dimLabel(dim) + "]").withStyle(color));

        if (sel.isComplete()) {
            sendSummary(sp, sel, false);
        }
        sendHud(sp, sel);
    }

    Region buildRegion(ServerPlayer sp) {
        Selection sel = selections.get(sp.getUUID());
        if (sel == null || !sel.isComplete()) {
            throw new IllegalStateException("选区未完成：请手持粘液球左键设点1、右键设点2");
        }
        ServerLevel w = sp.level();
        if (!w.dimension().equals(sel.dimension)) {
            throw new IllegalStateException("当前维度 [" + dimLabel(w.dimension())
                    + "] 与选区维度 [" + dimLabel(sel.dimension) + "] 不一致，请重新选点");
        }
        return new Region(
                new BlockPos(sel.minX(), w.getMinY(), sel.minZ()),
                new BlockPos(sel.maxX(), w.getMaxY(), sel.maxZ())
        );
    }

    String handleWandCommand(ServerPlayer sp, String action) {
        Selection sel = get(sp);
        switch (action) {
            case "toggle" -> {
                sel.enabled = !sel.enabled;
                return "粘液球选区模式已" + (sel.enabled ? "开启" : "关闭");
            }
            case "on" -> {
                sel.enabled = true;
                return "粘液球选区模式已开启（左键设点1，右键设点2）";
            }
            case "off" -> {
                sel.enabled = false;
                return "粘液球选区模式已关闭";
            }
            case "clear" -> {
                sel.clearPoints();
                return "已清空当前选区";
            }
            case "info" -> {
                if (!sel.hasAny()) {
                    return "选区模式=" + (sel.enabled ? "开启" : "关闭") + "，当前未设置选点";
                }
                if (!sel.isComplete()) {
                    String p = sel.hasPos1()
                            ? "点1=(" + sel.x1 + "," + sel.z1 + ") 未设点2"
                            : "点2=(" + sel.x2 + "," + sel.z2 + ") 未设点1";
                    return "选区模式=" + (sel.enabled ? "开启" : "关闭") + " [" + dimLabel(sel.dimension) + "] " + p;
                }
                return formatStats(sp.level(), sel) + " | 模式=" + (sel.enabled ? "开启" : "关闭");
            }
            default -> throw new IllegalArgumentException("未知 wand 操作: " + action);
        }
    }

    void tick(MinecraftServer server) {
        int tick = server.getTickCount();
        boolean drawParticles = (tick % 5 == 0);
        boolean updateHud = (tick % 10 == 0);
        if (!drawParticles && !updateHud) return;

        for (ServerPlayer sp : server.getPlayerList().getPlayers()) {
            if (isFakePlayer(sp)) continue;
            Selection sel = selections.get(sp.getUUID());
            if (sel == null || !sel.enabled || !sel.hasAny()) continue;
            if (!sp.level().dimension().equals(sel.dimension)) continue;

            if (drawParticles) {
                renderSelection(sp, sel);
            }
            if (updateHud && (sp.getMainHandItem().is(WAND) || sp.getOffhandItem().is(WAND))) {
                sendHud(sp, sel);
            }
        }
    }

    private void sendSummary(ServerPlayer sp, Selection sel, boolean actionbar) {
        ServerLevel w = sp.level();
        String msg = formatStats(w, sel);
        long vol = volume(w, sel);
        ChatFormatting style = vol > Region.MAX_BLOCKS ? ChatFormatting.GOLD : ChatFormatting.GREEN;
        Component text = Component.literal((actionbar ? "" : "[MachineState] ") + msg
                + (vol > Region.MAX_BLOCKS ? " (超出1G单区上限)" : "")).withStyle(style);
        if (actionbar) {
            sp.displayClientMessage(text, true);
        } else {
            sp.sendSystemMessage(text);
        }
    }

    private void sendHud(ServerPlayer sp, Selection sel) {
        if (sel.isComplete()) {
            sendSummary(sp, sel, true);
        } else if (sel.hasPos1()) {
            sp.displayClientMessage(Component.literal("选区 [" + dimLabel(sel.dimension) + "] 点1("
                    + sel.x1 + ", " + sel.z1 + ") | 右键设置点2").withStyle(ChatFormatting.YELLOW), true);
        } else if (sel.hasPos2()) {
            sp.displayClientMessage(Component.literal("选区 [" + dimLabel(sel.dimension) + "] 点2("
                    + sel.x2 + ", " + sel.z2 + ") | 左键设置点1").withStyle(ChatFormatting.YELLOW), true);
        }
    }

    private static long volume(ServerLevel w, Selection sel) {
        long dx = (long) sel.maxX() - sel.minX() + 1;
        long dz = (long) sel.maxZ() - sel.minZ() + 1;
        long dy = (long) w.getMaxY() - w.getMinY() + 1;
        return dx * dz * dy;
    }

    private static String formatStats(ServerLevel w, Selection sel) {
        int dx = sel.maxX() - sel.minX() + 1;
        int dz = sel.maxZ() - sel.minZ() + 1;
        int cx = (sel.maxX() >> 4) - (sel.minX() >> 4) + 1;
        int cz = (sel.maxZ() >> 4) - (sel.minZ() >> 4) + 1;
        long vol = volume(w, sel);
        return "选区 [" + dimLabel(sel.dimension) + "] (" + sel.minX() + "," + sel.minZ() + ")→("
                + sel.maxX() + "," + sel.maxZ() + ") | " + dx + "×" + dz + " (" + (cx * cz)
                + "区块, " + vol + "格)";
    }

    private void renderSelection(ServerPlayer sp, Selection sel) {
        ServerLevel w = sp.level();
        int[] budget = {MAX_PARTICLES_PER_TICK};

        if (!sel.isComplete()) {
            int px = sel.hasPos1() ? sel.x1 : sel.x2;
            int pz = sel.hasPos1() ? sel.z1 : sel.z2;
            int py = sel.hasPos1() ? sel.y1 : sel.y2;
            DustParticleOptions color = sel.hasPos1() ? COLOR_POS1 : COLOR_POS2;
            drawRect(w, sp, px, pz, px + 1.0, pz + 1.0, py, color, 0.5, budget);
            drawRect(w, sp, px, pz, px + 1.0, pz + 1.0, py + 1.0, color, 0.5, budget);
            drawPillar(w, sp, px + 0.5, pz + 0.5, Math.max(w.getMinY(), py - 4), Math.min(w.getMaxY() + 1, py + 8), color, 0.5, budget);
            return;
        }

        double x0 = sel.minX();
        double x1 = sel.maxX() + 1.0;
        double z0 = sel.minZ();
        double z1 = sel.maxZ() + 1.0;

        int yLo = Math.min(sel.y1, sel.y2);
        int yHi = Math.max(Math.max(sel.y1, sel.y2) + 1, yLo + 4);
        int playerY = sp.getBlockY();

        // Adaptive step so large selections stay smooth and within the per-tick particle budget.
        double perimeter = 2.0 * ((x1 - x0) + (z1 - z0));
        double step = Math.max(0.5, Math.min(4.0, perimeter / 60.0));

        // 1. Corner markers for Point 1 (red) and Point 2 (blue)
        double p1x = (sel.x1 == sel.minX()) ? x0 : x1;
        double p1z = (sel.z1 == sel.minZ()) ? z0 : z1;
        double p2x = (sel.x2 == sel.minX()) ? x0 : x1;
        double p2z = (sel.z2 == sel.minZ()) ? z0 : z1;
        int pillarLo = Math.max(w.getMinY(), Math.min(yLo, playerY) - 4);
        int pillarHi = Math.min(w.getMaxY() + 1, Math.max(yHi, playerY + 4) + 4);
        double vStep = Math.max(0.75, (pillarHi - pillarLo) / 14.0);

        drawPillar(w, sp, p1x, p1z, pillarLo, pillarHi, COLOR_POS1, vStep, budget);
        drawPillar(w, sp, p2x, p2z, pillarLo, pillarHi, COLOR_POS2, vStep, budget);

        // Other two vertical corners in cyan
        double[][] corners = {{x0, z0}, {x0, z1}, {x1, z0}, {x1, z1}};
        for (double[] c : corners) {
            if ((c[0] == p1x && c[1] == p1z) || (c[0] == p2x && c[1] == p2z)) continue;
            drawPillar(w, sp, c[0], c[1], yLo, yHi, COLOR_EDGE, Math.max(0.75, (yHi - yLo) / 10.0), budget);
        }

        // 2. Top & bottom horizontal frames
        drawRect(w, sp, x0, z0, x1, z1, yLo, COLOR_EDGE, step, budget);
        drawRect(w, sp, x0, z0, x1, z1, yHi, COLOR_EDGE, step, budget);

        // 3. Player altitude guide ring when flying outside [yLo, yHi]
        if (playerY < yLo - 4 || playerY > yHi + 4) {
            drawRect(w, sp, x0, z0, x1, z1, playerY, COLOR_EDGE, step, budget);
        }
    }

    private void drawRect(ServerLevel w, ServerPlayer sp, double x0, double z0, double x1, double z1,
                          double y, DustParticleOptions particle, double step, int[] budget) {
        drawLineX(w, sp, x0, x1, y, z0, particle, step, budget);
        drawLineX(w, sp, x0, x1, y, z1, particle, step, budget);
        drawLineZ(w, sp, z0, z1, y, x0, particle, step, budget);
        drawLineZ(w, sp, z0, z1, y, x1, particle, step, budget);
    }

    private void drawLineX(ServerLevel w, ServerPlayer sp, double x0, double x1, double y, double z,
                           DustParticleOptions particle, double step, int[] budget) {
        double start = Math.max(x0, Math.floor((sp.getX() - 64.0) / step) * step);
        double end = Math.min(x1, sp.getX() + 64.0);
        if (start > end) return;
        for (double x = start; x <= end && budget[0] > 0; x += step) {
            emit(w, sp, particle, x, y, z, budget);
        }
        emit(w, sp, particle, x1, y, z, budget);
    }

    private void drawLineZ(ServerLevel w, ServerPlayer sp, double z0, double z1, double y, double x,
                           DustParticleOptions particle, double step, int[] budget) {
        double start = Math.max(z0, Math.floor((sp.getZ() - 64.0) / step) * step);
        double end = Math.min(z1, sp.getZ() + 64.0);
        if (start > end) return;
        for (double z = start; z <= end && budget[0] > 0; z += step) {
            emit(w, sp, particle, x, y, z, budget);
        }
        emit(w, sp, particle, x, y, z1, budget);
    }

    private void drawPillar(ServerLevel w, ServerPlayer sp, double x, double z, double y0, double y1,
                            DustParticleOptions particle, double step, int[] budget) {
        double dx = sp.getX() - x;
        double dz = sp.getZ() - z;
        if (dx * dx + dz * dz > MAX_RENDER_DIST_SQ) return;
        double start = Math.max(y0, sp.getY() - 48.0);
        double end = Math.min(y1, sp.getY() + 48.0);
        if (start > end) return;
        for (double y = start; y <= end && budget[0] > 0; y += step) {
            emit(w, sp, particle, x, y, z, budget);
        }
        emit(w, sp, particle, x, y1, z, budget);
    }

    private void emit(ServerLevel w, ServerPlayer sp, DustParticleOptions particle,
                      double x, double y, double z, int[] budget) {
        if (budget[0] <= 0) return;
        double dx = sp.getX() - x;
        double dy = sp.getY() - y;
        double dz = sp.getZ() - z;
        if (dx * dx + dy * dy + dz * dz > MAX_RENDER_DIST_SQ) return;
        w.sendParticles(sp, particle, true, false, x, y, z, 1, 0.0, 0.0, 0.0, 0.0);
        budget[0]--;
    }

    static String dimLabel(ResourceKey<Level> dim) {
        if (dim == null) return "未知";
        if (Level.OVERWORLD.equals(dim)) return "主世界(0)";
        if (Level.NETHER.equals(dim)) return "下界(-1)";
        if (Level.END.equals(dim)) return "末地(1)";
        return dim.toString();
    }
}
