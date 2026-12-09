package com.example.witheraura;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.DisconnectedScreen;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.TitleScreen;
import net.minecraft.client.gui.screen.multiplayer.ConnectScreen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.network.ServerAddress;
import net.minecraft.client.network.ServerInfo;
import net.minecraft.client.option.GraphicsMode;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.render.RenderTickCounter;
import net.minecraft.client.util.InputUtil;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.ItemEnchantmentsComponent;
import net.minecraft.enchantment.Enchantments;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.mob.HostileEntity;
import net.minecraft.entity.mob.WitherSkeletonEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.SwordItem;
import net.minecraft.particle.ParticlesMode;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.scoreboard.Scoreboard;
import net.minecraft.scoreboard.ScoreboardDisplaySlot;
import net.minecraft.scoreboard.ScoreboardEntry;
import net.minecraft.scoreboard.ScoreboardObjective;
import net.minecraft.scoreboard.Team;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.math.MathHelper;
import org.lwjgl.glfw.GLFW;

import java.io.*;
import java.util.Locale;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class WitherAuraClient implements ClientModInitializer {
    private static ModConfig cfg;
    private static KeyBinding keyZ, keyX, keyF9;
    private final Random rng = new Random();

    private boolean enabled = false, zWasDown = false, xWasDown = false, f9WasDown = false, graphicsSaved = false, optionsDirty = true, awaitingPayConfirm = false;
    private int savedViewDist = 8, savedSimDist = 8, savedBiomeBlend = 2, savedMaxFps = 60, pendingSlot = -1, tickCount = 0, hudWidth = 180, lastTargetId = -1;
    private double savedEntityScale = 1.0, savedFovEffect = 1.0, savedDistortion = 1.0, savedGlintSpeed = 0.5, savedGlintStrength = 0.75, savedMasterVol = 1.0;
    private double pendingPayAmount = 0.0, totalMoney = 0.0, currentBalance = 0.0, totalPaidMoney = 0.0, balanceBeforePay = 0.0, pendingConfirmPaid = 0.0;
    private boolean savedShadows = true, savedBob = true, savedAo = true;
    private ParticlesMode savedParticles = ParticlesMode.ALL;
    private GraphicsMode savedGraphics = GraphicsMode.FANCY;
    private String hudL1 = "", hudL2 = "", hudL3 = "", hudL4 = "", hudL5 = "", hudL6 = "";

    private ServerInfo lastServer = null;
    private long disconnectTime = 0, reconnectDelayMs = 300_000L;
    private long sessionStartTime = 0, targetFirstSeenTime = 0, currentReactDelay = 0, nextAtk = 0, switchTime = 0, lockAtkUntil = 0;
    private long nextF12Time = 0, scheduledPayTime = 0, lastPayExecTime = 0, payConfirmDeadline = 0, leftPosTime = 0, lastHomeExecTime = 0, currentHomeDelayMs = 600_000L;

    private static final Pattern MONEY_PATTERN = Pattern.compile("\\$\\s*([0-9]+(?:[.,][0-9]+)?)\\s*([kKmMbB]?)");
    private static final Pattern SB_BALANCE_PATTERN = Pattern.compile("(?:^|Money:?\\s*|Balance:?\\s*|\\s)\\$\\s*([0-9]+(?:[.,][0-9]+)?)\\s*([kKmMbB]?)(?:\\b|$)", Pattern.CASE_INSENSITIVE);

    public static boolean isNoRenderActive() {
        if (cfg == null || !cfg.noRender) return false;
        MinecraftClient mc = MinecraftClient.getInstance();
        return mc != null && mc.player != null && mc.world != null;
    }

    @Override
    public void onInitializeClient() {
        cfg = ModConfig.load();
        resetSessionStats();
        keyZ = KeyBindingHelper.registerKeyBinding(new KeyBinding("Bật/Tắt Auto-Click Wither (Z)", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_Z, "Wither Utility"));
        keyX = KeyBindingHelper.registerKeyBinding(new KeyBinding("Đổi Chế Độ Mục Tiêu (X)", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_X, "Wither Utility"));
        keyF9 = KeyBindingHelper.registerKeyBinding(new KeyBinding("Mở Menu Cài Đặt (F9)", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_F9, "Wither Utility"));

        ClientSendMessageEvents.ALLOW_COMMAND.register(command -> {
            String c = command.trim().toLowerCase(Locale.ROOT);
            if ("set".equals(c) || "/set".equals(c)) {
                MinecraftClient mc = MinecraftClient.getInstance();
                if (mc.player != null) setHomePosition(mc.player);
                return false;
            }
            return true;
        });

        ScreenEvents.AFTER_INIT.register((client, screen, sw, sh) -> {
            if (screen instanceof DisconnectedScreen) {
                ScreenEvents.afterRender(screen).register((scr, ctx, mx, my, delta) -> renderReconnectOverlay(client, ctx, scr));
            }
        });

        ClientPlayConnectionEvents.JOIN.register((h, s, c) -> { resetSessionStats(); optionsDirty = true; });
        ClientPlayConnectionEvents.DISCONNECT.register((h, c) -> resetSessionStats());
        ClientTickEvents.START_CLIENT_TICK.register(this::tick);
        HudRenderCallback.EVENT.register(this::renderHud);
        ClientReceiveMessageEvents.GAME.register((msg, overlay) -> parseMoneyChat(msg.getString()));
        ClientReceiveMessageEvents.CHAT.register((msg, s, sender, p, t) -> parseMoneyChat(msg.getString()));
    }

    private void renderReconnectOverlay(MinecraftClient mc, DrawContext ctx, Screen scr) {
        if (!cfg.autoReconnect || lastServer == null || disconnectTime == 0) return;
        long remain = Math.max(0L, reconnectDelayMs - (System.currentTimeMillis() - disconnectTime));
        String txt = "🔁 Tự động vô lại [" + lastServer.address + "] sau: " + formatDuration(remain);
        int w = mc.textRenderer.getWidth(txt) + 16;
        int x = (scr.width - w) / 2;
        ctx.fill(x, 10, x + w, 28, 0xDD0D1017);
        ctx.fill(x, 10, x + w, 12, 0xFF00E5FF);
        ctx.drawTextWithShadow(mc.textRenderer, txt, x + 8, 16, 0x69F0AE);
    }

    public void resetSessionStats() {
        sessionStartTime = System.currentTimeMillis();
        leftPosTime = 0;
        lastHomeExecTime = 0;
        currentHomeDelayMs = rollHomeDelayMs();
        totalMoney = 0.0;
        currentBalance = 0.0;
        totalPaidMoney = 0.0;
        scheduledPayTime = 0;
        pendingPayAmount = 0.0;
        awaitingPayConfirm = false;
        balanceBeforePay = 0.0;
        pendingConfirmPaid = 0.0;
        payConfirmDeadline = 0;
        lastTargetId = -1;
    }

    public long rollHomeDelayMs() {
        int mn = MathHelper.clamp(Math.min(cfg.autoHomeMinMinutes, cfg.autoHomeMaxMinutes), 1, 1440);
        int mx = MathHelper.clamp(Math.max(cfg.autoHomeMinMinutes, cfg.autoHomeMaxMinutes), mn, 1440);
        int minMs = mn * 60_000;
        int maxMs = (mn == mx) ? (mx * 60_000 + 55_000) : (mx * 60_000);
        return gauss(minMs, maxMs) + rng.nextInt(1000);
    }

    // Áp dụng cấu hình tối ưu mượt & mức FPS tùy chỉnh (chỉ chạy khi thay đổi để không gây lag tick)
    public void syncPerformanceOptions(MinecraftClient mc) {
        if (mc.options == null || !optionsDirty) return;
        optionsDirty = false;
        boolean optimize = cfg.noRender || cfg.boostFps;
        if (optimize) {
            if (!graphicsSaved) {
                savedViewDist = mc.options.getViewDistance().getValue();
                savedSimDist = mc.options.getSimulationDistance().getValue();
                savedEntityScale = mc.options.getEntityDistanceScaling().getValue();
                savedShadows = mc.options.getEntityShadows().getValue();
                savedBob = mc.options.getBobView().getValue();
                savedAo = mc.options.getAo().getValue();
                savedBiomeBlend = mc.options.getBiomeBlendRadius().getValue();
                savedFovEffect = mc.options.getFovEffectScale().getValue();
                savedDistortion = mc.options.getDistortionEffectScale().getValue();
                savedGlintSpeed = mc.options.getGlintSpeed().getValue();
                savedGlintStrength = mc.options.getGlintStrength().getValue();
                savedParticles = mc.options.getParticles().getValue();
                savedGraphics = mc.options.getGraphicsMode().getValue();
                savedMaxFps = mc.options.getMaxFps().getValue();
                savedMasterVol = mc.options.getSoundVolumeOption(SoundCategory.MASTER).getValue();
                graphicsSaved = true;
            }
            mc.options.getViewDistance().setValue(2);
            mc.options.getSimulationDistance().setValue(5);
            mc.options.getEntityDistanceScaling().setValue(0.5);
            mc.options.getEntityShadows().setValue(false);
            mc.options.getBobView().setValue(false);
            mc.options.getAo().setValue(false);
            mc.options.getBiomeBlendRadius().setValue(0);
            mc.options.getFovEffectScale().setValue(0.0);
            mc.options.getDistortionEffectScale().setValue(0.0);
            mc.options.getGlintSpeed().setValue(0.0);
            mc.options.getGlintStrength().setValue(0.0);
            mc.options.getParticles().setValue(ParticlesMode.MINIMAL);
            mc.options.getGraphicsMode().setValue(GraphicsMode.FAST);
            mc.options.getMaxFps().setValue(MathHelper.clamp(cfg.targetFps, 30, 260));
            mc.options.getSoundVolumeOption(SoundCategory.MASTER).setValue(cfg.noRender ? 0.0 : savedMasterVol);
        } else if (graphicsSaved) {
            mc.options.getViewDistance().setValue(savedViewDist);
            mc.options.getSimulationDistance().setValue(savedSimDist);
            mc.options.getEntityDistanceScaling().setValue(savedEntityScale);
            mc.options.getEntityShadows().setValue(savedShadows);
            mc.options.getBobView().setValue(savedBob);
            mc.options.getAo().setValue(savedAo);
            mc.options.getBiomeBlendRadius().setValue(savedBiomeBlend);
            mc.options.getFovEffectScale().setValue(savedFovEffect);
            mc.options.getDistortionEffectScale().setValue(savedDistortion);
            mc.options.getGlintSpeed().setValue(savedGlintSpeed);
            mc.options.getGlintStrength().setValue(savedGlintStrength);
            mc.options.getParticles().setValue(savedParticles);
            mc.options.getGraphicsMode().setValue(savedGraphics);
            mc.options.getMaxFps().setValue(savedMaxFps);
            mc.options.getSoundVolumeOption(SoundCategory.MASTER).setValue(savedMasterVol);
            graphicsSaved = false;
        }
    }

    private double extractMoneyValue(String numStr, String unitStr) {
        double v = Double.parseDouble(numStr.replace(",", ""));
        String u = unitStr.toUpperCase(Locale.ROOT);
        if ("K".equals(u)) v *= 1e3;
        else if ("M".equals(u)) v *= 1e6;
        else if ("B".equals(u)) v *= 1e9;
        return v;
    }

    private void updateBalanceFromScoreboard(MinecraftClient mc) {
        long now = System.currentTimeMillis();
        if (mc.world == null || now - lastPayExecTime < 3500) return;
        Scoreboard sb = mc.world.getScoreboard();
        ScoreboardObjective obj = sb.getObjectiveForSlot(ScoreboardDisplaySlot.SIDEBAR);
        if (obj == null) return;
        int checked = 0;
        for (ScoreboardEntry entry : sb.getScoreboardEntries(obj)) {
            if (++checked > 12) break;
            Team team = sb.getScoreHolderTeam(entry.owner());
            String line = Formatting.strip(Team.decorateName(team, entry.name()).getString());
            if (line != null && line.contains("$")) {
                Matcher m = SB_BALANCE_PATTERN.matcher(line.trim());
                if (m.find()) {
                    try {
                        double newBal = extractMoneyValue(m.group(1), m.group(2));
                        if (awaitingPayConfirm) {
                            double dropped = balanceBeforePay - newBal;
                            if (pendingConfirmPaid > 0 && dropped >= pendingConfirmPaid * 0.5) {
                                totalPaidMoney += pendingConfirmPaid;
                                awaitingPayConfirm = false;
                                pendingConfirmPaid = 0.0;
                            } else if (now >= payConfirmDeadline) {
                                awaitingPayConfirm = false;
                                pendingConfirmPaid = 0.0;
                            }
                        }
                        currentBalance = newBal;
                        return;
                    } catch (Exception ignored) {}
                }
            }
        }
    }

    private void parseMoneyChat(String raw) {
        if (raw == null || raw.contains("[WitherAura]")) return;
        String clean = Formatting.strip(raw);
        if (clean == null) return;
        String low = clean.toLowerCase(Locale.ROOT);

        if (awaitingPayConfirm && (low.contains("not enough") || low.contains("insufficient") || low.contains("offline")
                || low.contains("not found") || low.contains("cannot pay") || low.contains("can't pay")
                || low.contains("wait another") || low.contains("cooldown") || low.contains("failed"))) {
            awaitingPayConfirm = false;
            pendingConfirmPaid = 0.0;
            return;
        }

        if (!clean.contains("$")) return;
        Matcher m = MONEY_PATTERN.matcher(clean);
        if (!m.find()) return;
        try {
            double v = extractMoneyValue(m.group(1), m.group(2));
            if (v <= 0) return;

            String targetLow = cfg.payTarget == null ? "" : cfg.payTarget.trim().toLowerCase(Locale.ROOT);
            boolean targetMatch = !targetLow.isEmpty() && low.contains(targetLow) && (low.contains("paid") || low.contains("sent") || low.contains("chuyển"));
            boolean isOutgoingPay = (low.contains("you paid") || low.contains("you have paid")
                    || low.contains("you sent") || low.contains("you gave")
                    || low.contains("đã chuyển") || low.contains("đã gửi") || targetMatch)
                    && !low.contains("paid you") && !low.contains("sent you");
            if (isOutgoingPay) {
                if (awaitingPayConfirm) {
                    totalPaidMoney += v;
                    awaitingPayConfirm = false;
                    pendingConfirmPaid = 0.0;
                    currentBalance = Math.max(0.0, currentBalance - v);
                }
                return;
            }

            if (low.contains("balance") || low.contains("số dư") || low.contains("you have $")) { currentBalance = v; return; }
            if (low.contains("paid ") || low.contains("sent ")) return;
            totalMoney += v;
            currentBalance += v;
        } catch (Exception ignored) {}
    }

    private void updateHudCache(MinecraftClient mc) {
        long now = System.currentTimeMillis();
        long ms = Math.max(1000L, now - sessionStartTime);
        double perHour = totalMoney / (ms / 3600000.0);
        int hp = mc.player != null ? Math.round(mc.player.getHealth()) : 0;
        int food = mc.player != null ? mc.player.getHungerManager().getFoodLevel() : 0;
        int fps = mc.getCurrentFps();

        hudL1 = "⏱ " + formatDuration(ms) + " | FPS: " + fps + " | ♥ " + hp + " | 🍗 " + food;
        hudL2 = "💰 Farm/giờ: $" + formatMoney(perHour) + "/h (Tổng: $" + formatMoney(totalMoney) + ")";
        hudL3 = "💸 Số dư Pay (" + (cfg.autoPay ? "BẬT" : "TẮT") + "): $" + formatMoney(currentBalance) + " / $" + formatMoney(cfg.payTrigger);
        hudL4 = "✅ Đã Pay: $" + formatMoney(totalPaidMoney) + " -> " + (cfg.payTarget.isBlank() ? "Chưa đặt" : cfg.payTarget);
        hudL5 = "⚔ AutoClick: " + (enabled ? "BẬT" : "TẮT") + (cfg.onlyWither ? " [Wither]" : " [Mọi Quái]") + " | [F9] Menu";

        if (!cfg.autoHome) hudL6 = "";
        else if (!cfg.homePosSet) hudL6 = "📍 Chưa /set vị trí (Gõ /set để lưu)";
        else if (leftPosTime > 0) hudL6 = "🏠 Rời vị trí: " + formatDuration(now - leftPosTime) + " / " + formatDuration(currentHomeDelayMs) + " -> /" + cfg.homeCmd;
        else hudL6 = "📍 Đúng vị trí /set (Random " + cfg.autoHomeMinMinutes + "-" + cfg.autoHomeMaxMinutes + "p)";

        hudWidth = Math.max(mc.textRenderer.getWidth(hudL1), Math.max(mc.textRenderer.getWidth(hudL2),
                Math.max(mc.textRenderer.getWidth(hudL3), Math.max(mc.textRenderer.getWidth(hudL4),
                Math.max(mc.textRenderer.getWidth(hudL5), mc.textRenderer.getWidth(hudL6)))))) + 14;
    }

    private void renderHud(DrawContext ctx, RenderTickCounter tc) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.player == null || mc.options.hudHidden) return;

        if (cfg.noRender) {
            int sw = ctx.getScaledWindowWidth(), sh = ctx.getScaledWindowHeight();
            ctx.fill(0, 0, sw, sh, 0xFF05070B);
            if (mc.currentScreen == null) {
                String fpsLabel = cfg.targetFps >= 260 ? "MAX" : String.valueOf(cfg.targetFps);
                String txt = "⚡ VPS NO RENDER MODE (0% 3D / " + fpsLabel + " FPS) - Bấm F9 để tắt ⚡";
                ctx.drawTextWithShadow(mc.textRenderer, txt, (sw - mc.textRenderer.getWidth(txt)) / 2, sh / 2 - 6, 0x00E5FF);
            }
        }

        if (!cfg.showHud || hudL1.isEmpty()) return;
        int h = hudL6.isEmpty() ? 67 : 78;
        ctx.fill(5, 5, 5 + hudWidth, h, 0xCC0D1017);
        ctx.fill(5, 5, 7, h, 0xFF00E5FF);
        ctx.drawTextWithShadow(mc.textRenderer, hudL1, 11, 9, 0xE0F7FA);
        ctx.drawTextWithShadow(mc.textRenderer, hudL2, 11, 20, 0x69F0AE);
        ctx.drawTextWithShadow(mc.textRenderer, hudL3, 11, 31, 0xFFD740);
        ctx.drawTextWithShadow(mc.textRenderer, hudL4, 11, 42, 0xEA80FC);
        ctx.drawTextWithShadow(mc.textRenderer, hudL5, 11, 53, enabled ? 0x00E5FF : 0xFF5252);
        if (!hudL6.isEmpty()) ctx.drawTextWithShadow(mc.textRenderer, hudL6, 11, 64, leftPosTime > 0 ? 0xFFAB40 : 0x80CBC4);
    }
    private void tick(MinecraftClient mc) {
        long now = System.currentTimeMillis();

        if (mc.getCurrentServerEntry() != null) {
            lastServer = mc.getCurrentServerEntry();
        }
        handleAutoReconnect(mc, now);

        if (mc.player == null || mc.world == null || mc.interactionManager == null) return;
        ClientPlayerEntity p = mc.player;
        long win = mc.getWindow().getHandle();

        syncPerformanceOptions(mc);
        if (++tickCount % 20 == 0) updateHudCache(mc);
        if (tickCount % 60 == 0) updateBalanceFromScoreboard(mc);

        if (nextF12Time == 0) nextF12Time = now + gauss(300000, 320000);
        else if (now >= nextF12Time) {
            if (mc.currentScreen == null) {
                mc.keyboard.onKey(win, GLFW.GLFW_KEY_F12, 0, GLFW.GLFW_PRESS, 0);
                mc.keyboard.onKey(win, GLFW.GLFW_KEY_F12, 0, GLFW.GLFW_RELEASE, 0);
            }
            nextF12Time = now + gauss(300000, 320000);
        }

        boolean zDown = mc.currentScreen == null && InputUtil.isKeyPressed(win, GLFW.GLFW_KEY_Z);
        boolean xDown = mc.currentScreen == null && InputUtil.isKeyPressed(win, GLFW.GLFW_KEY_X);
        boolean f9Down = mc.currentScreen == null && InputUtil.isKeyPressed(win, GLFW.GLFW_KEY_F9);
        boolean tZ = (zDown && !zWasDown), tX = (xDown && !xWasDown), tF9 = (f9Down && !f9WasDown);
        while (keyZ.wasPressed()) tZ = true;
        while (keyX.wasPressed()) tX = true;
        while (keyF9.wasPressed()) tF9 = true;
        zWasDown = zDown; xWasDown = xDown; f9WasDown = f9Down;

        if (tF9) { mc.setScreen(new WitherSettingsScreen(this)); return; }
        if (tZ) {
            enabled = !enabled;
            lastTargetId = -1;
            updateHudCache(mc);
            msg(p, enabled ? "[WitherAura] ĐÃ BẬT Auto-Click (Z)" : "[WitherAura] ĐÃ TẮT (Z)", enabled ? Formatting.GREEN : Formatting.RED);
        }
        if (tX) {
            cfg.onlyWither = !cfg.onlyWither;
            cfg.save();
            lastTargetId = -1;
            updateHudCache(mc);
            msg(p, "[WitherAura] Chế độ: " + (cfg.onlyWither ? "CHỈ WITHER" : "MỌI QUÁI"), Formatting.GOLD);
        }

        handleAutoPay(mc, p, now);
        handleAutoHomeByPosition(mc, p, now);

        if (!enabled) return;

        if (p.getHealth() <= cfg.minHealth || (cfg.panicPlayer && hasNearPlayer(mc, p))) {
            enabled = false;
            msg(p, "[WitherAura] Tự ngắt an toàn!", Formatting.RED);
            return;
        }
        if (mc.currentScreen != null) return;

        if (isEatingOrHoldingFood(mc, p)) {
            pendingSlot = -1;
            return;
        }

        if (cfg.autoSword && !isHoldingSword(p)) {
            autoSwitchSword(p, now);
            return;
        }
        if (cfg.autoSword) autoSwitchSword(p, now);
        if (isBroken(p.getMainHandStack())) return;

        if (mc.crosshairTarget instanceof EntityHitResult ehr && ehr.getEntity() instanceof LivingEntity le && le.isAlive() && !le.isRemoved()) {
            boolean validMob = cfg.onlyWither ? (le instanceof WitherSkeletonEntity) : (le instanceof HostileEntity && !(le instanceof PlayerEntity));
            if (validMob) {
                if (le.getId() != lastTargetId) {
                    lastTargetId = le.getId();
                    targetFirstSeenTime = now;
                    currentReactDelay = gauss(cfg.minReactMs, cfg.maxReactMs);
                }
                if (now - targetFirstSeenTime >= currentReactDelay && now >= lockAtkUntil && now >= nextAtk && p.getAttackCooldownProgress(0.5f) >= 1.0f) {
                    mc.interactionManager.attackEntity(p, le);
                    p.swingHand(Hand.MAIN_HAND);
                    long jitter = gauss(cfg.minAttackJitterMs, cfg.maxAttackJitterMs);
                    if (rng.nextDouble() < 0.08) jitter += gauss(40, 130);
                    nextAtk = now + jitter;
                }
                return;
            }
        }
        lastTargetId = -1;
    }

    private void handleAutoReconnect(MinecraftClient mc, long now) {
        if (!cfg.autoReconnect || lastServer == null || lastServer.address == null || lastServer.address.isBlank()) {
            disconnectTime = 0;
            return;
        }
        if (mc.currentScreen instanceof DisconnectedScreen) {
            if (disconnectTime == 0) {
                disconnectTime = now;
                reconnectDelayMs = Math.max(1, cfg.reconnectMinutes) * 60_000L + rng.nextInt(10_000);
            } else if (now - disconnectTime >= reconnectDelayMs) {
                disconnectTime = 0;
                ConnectScreen.connect(new TitleScreen(), mc, ServerAddress.parse(lastServer.address), lastServer, false, null);
            }
        } else {
            disconnectTime = 0;
        }
    }

    public void setHomePosition(ClientPlayerEntity p) {
        cfg.homeX = p.getX();
        cfg.homeY = p.getY();
        cfg.homeZ = p.getZ();
        cfg.homePosSet = true;
        cfg.save();
        leftPosTime = 0;
        lastHomeExecTime = 0;
        currentHomeDelayMs = rollHomeDelayMs();
        String posStr = String.format(Locale.US, "%.2f, %.2f, %.2f", cfg.homeX, cfg.homeY, cfg.homeZ);
        p.sendMessage(Text.literal("[WitherAura] Đã lưu vị trí (/set): " + posStr).formatted(Formatting.GREEN), false);
        msg(p, "[WitherAura] Đã /set vị trí: " + posStr, Formatting.GREEN);
    }

    private void handleAutoHomeByPosition(MinecraftClient mc, ClientPlayerEntity p, long now) {
        if (!cfg.autoHome || !cfg.homePosSet) { leftPosTime = 0; return; }
        if (now - lastHomeExecTime < 15_000L) return;

        double dx = p.getX() - cfg.homeX, dy = p.getY() - cfg.homeY, dz = p.getZ() - cfg.homeZ;
        if ((dx * dx + dy * dy + dz * dz) > (0.05 * 0.05)) {
            if (leftPosTime == 0) {
                leftPosTime = now;
                currentHomeDelayMs = rollHomeDelayMs();
            }
            if (now - leftPosTime >= currentHomeDelayMs && mc.currentScreen == null) {
                String cmd = cfg.homeCmd == null ? "home 1" : cfg.homeCmd.trim();
                if (cmd.startsWith("/")) cmd = cmd.substring(1).trim();
                if (!cmd.isEmpty()) {
                    p.networkHandler.sendChatCommand(cmd);
                    msg(p, "[WitherAura] Rời vị trí " + formatDuration(currentHomeDelayMs) + " -> /" + cmd, Formatting.AQUA);
                }
                lastHomeExecTime = now;
                leftPosTime = 0;
                currentHomeDelayMs = rollHomeDelayMs();
                lockAtkUntil = now + gauss(600, 1400);
                lastTargetId = -1;
            }
        } else {
            leftPosTime = 0;
        }
    }

    private void handleAutoPay(MinecraftClient mc, ClientPlayerEntity p, long now) {
        if (awaitingPayConfirm && now >= payConfirmDeadline) {
            awaitingPayConfirm = false;
            pendingConfirmPaid = 0.0;
        }
        if (!cfg.autoPay || cfg.payTarget == null || cfg.payTarget.trim().isEmpty() || now - lastPayExecTime < 15_000L) return;
        if (scheduledPayTime == 0 && currentBalance >= cfg.payTrigger) {
            double minP = Math.min(cfg.payMin, cfg.payMax), maxP = Math.max(cfg.payMin, cfg.payMax);
            double safeCap = currentBalance >= 1e6 ? Math.max(0.0, currentBalance - 150_000.0) : currentBalance * 0.98;
            pendingPayAmount = Math.min(minP + rng.nextDouble() * (maxP - minP), safeCap);
            if (pendingPayAmount > 0) scheduledPayTime = now + gauss(1800, 4500);
        }
        if (scheduledPayTime > 0 && now >= scheduledPayTime && mc.currentScreen == null) {
            executePayCommand(p, pendingPayAmount);
            scheduledPayTime = 0;
            pendingPayAmount = 0.0;
            lockAtkUntil = now + gauss(350, 750);
        }
    }

    public void executePayCommand(ClientPlayerEntity p, double amount) {
        if (cfg.payTarget == null || cfg.payTarget.trim().isEmpty()) { msg(p, "[WitherAura] Chưa nhập tên người nhận (F9)!", Formatting.RED); return; }
        double actualPaid; String amtStr;
        if (cfg.useShortPayFormat && amount >= 1e6) {
            double m = Math.floor((amount / 1e6) * 10.0) / 10.0;
            actualPaid = m * 1e6;
            amtStr = (m == (long) m) ? String.format(Locale.US, "%dM", (long) m) : String.format(Locale.US, "%.1fM", m);
        } else {
            long floored = (long) Math.floor(amount); actualPaid = floored; amtStr = String.valueOf(floored);
        }
        if (actualPaid <= 0) return;

        long now = System.currentTimeMillis();
        balanceBeforePay = currentBalance;
        pendingConfirmPaid = actualPaid;
        awaitingPayConfirm = true;
        payConfirmDeadline = now + 10_000L;
        lastPayExecTime = now;

        String cmd = "pay " + cfg.payTarget.trim() + " " + amtStr;
        p.networkHandler.sendChatCommand(cmd);
        msg(p, "[WitherAura] Đang gửi lệnh: /" + cmd, Formatting.AQUA);
    }

    private boolean isEatingOrHoldingFood(MinecraftClient mc, ClientPlayerEntity p) {
        boolean mainFood = p.getMainHandStack().contains(DataComponentTypes.FOOD);
        boolean offFood = p.getOffHandStack().contains(DataComponentTypes.FOOD);
        if ((p.isUsingItem() || mc.options.useKey.isPressed()) && (mainFood || offFood)) return true;
        return mainFood && p.getHungerManager().isNotFull();
    }

    private boolean isHoldingSword(ClientPlayerEntity p) {
        ItemStack s = p.getMainHandStack();
        return s.getItem() instanceof SwordItem || s.isIn(ItemTags.SWORDS);
    }

    private void autoSwitchSword(ClientPlayerEntity p, long now) {
        int best = -1; double bestScore = -1;
        for (int i = 0; i < 9; i++) {
            ItemStack s = p.getInventory().getStack(i);
            if ((s.getItem() instanceof SwordItem || s.isIn(ItemTags.SWORDS)) && !isBroken(s)) {
                var ench = s.getOrDefault(DataComponentTypes.ENCHANTMENTS, ItemEnchantmentsComponent.DEFAULT);
                int loot = ench.getEnchantments().stream().filter(e -> e.matchesKey(Enchantments.LOOTING)).mapToInt(ench::getLevel).findFirst().orElse(0);
                double sc = loot * 100.0 + (s.getMaxDamage() - s.getDamage()) * 0.001;
                if (sc > bestScore) { bestScore = sc; best = i; }
            }
        }
        if (best == -1 || p.getInventory().selectedSlot == best) { pendingSlot = -1; return; }
        if (pendingSlot != best) { pendingSlot = best; switchTime = now + gauss(50, 120); return; }
        if (now >= switchTime) { p.getInventory().selectedSlot = pendingSlot; pendingSlot = -1; lockAtkUntil = now + gauss(50, 120); }
    }

    private boolean isBroken(ItemStack s) { return s.isDamageable() && (s.getMaxDamage() - s.getDamage()) <= cfg.minDurability; }
    private boolean hasNearPlayer(MinecraftClient mc, ClientPlayerEntity self) {
        return mc.world.getPlayers().stream().anyMatch(o -> o != self && o.isAlive() && !o.isSpectator() && !o.isInvisible() && self.squaredDistanceTo(o) <= cfg.panicRadius * cfg.panicRadius);
    }
    private int gauss(int min, int max) { return min >= max ? min : MathHelper.clamp((int) Math.round((min + max) / 2.0 + rng.nextGaussian() * ((max - min) / 3.8)), min, max); }
    private static String formatDuration(long ms) { long s = ms / 1000; return String.format("%02d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60); }
    public static String formatMoney(double v) {
        if (v >= 1e9) return String.format(Locale.US, "%.2fB", v / 1e9);
        if (v >= 1e6) return String.format(Locale.US, "%.1fM", v / 1e6);
        if (v >= 1e3) return String.format(Locale.US, "%.1fK", v / 1e3);
        return String.format(Locale.US, "%.0f", v);
    }
    public static double parseMoneyInput(String in, double fb) {
        if (in == null || in.isBlank()) return fb;
        try {
            String s = in.trim().toUpperCase(Locale.ROOT).replace(",", "").replace("$", "");
            double m = 1.0;
            if (s.endsWith("B")) { m = 1e9; s = s.substring(0, s.length() - 1).trim(); }
            else if (s.endsWith("M")) { m = 1e6; s = s.substring(0, s.length() - 1).trim(); }
            else if (s.endsWith("K")) { m = 1e3; s = s.substring(0, s.length() - 1).trim(); }
            return Math.max(0.0, Double.parseDouble(s) * m);
        } catch (Exception e) { return fb; }
    }
    private void msg(ClientPlayerEntity p, String t, Formatting c) {
        if (!cfg.silentMode) {
            p.sendMessage(Text.literal(t).formatted(c), true);
            if (!cfg.noRender) p.playSound(SoundEvents.UI_BUTTON_CLICK.value(), 0.5f, 1.2f);
        }
    }
    public static class WitherSettingsScreen extends Screen {
        private final WitherAuraClient mod;
        private TextFieldWidget targetF, trigF, minF, maxF, homeCmdF, homeMinF, reconMinF;
        protected WitherSettingsScreen(WitherAuraClient mod) { super(Text.literal("Settings")); this.mod = mod; }

        @Override
        protected void init() {
            int cx = this.width / 2, cy = this.height / 2, L = cx - 155, R = cx + 5;
            targetF = addField(L, cy - 71, 150, cfg.payTarget);
            trigF = addField(R, cy - 71, 150, formatMoney(cfg.payTrigger));
            minF = addField(L, cy - 42, 150, formatMoney(cfg.payMin));
            maxF = addField(R, cy - 42, 150, formatMoney(cfg.payMax));
            homeCmdF = addField(L, cy - 13, 100, cfg.homeCmd);
            homeMinF = addField(L + 105, cy - 13, 100, cfg.autoHomeMinMinutes + "-" + cfg.autoHomeMaxMinutes);
            reconMinF = addField(L + 210, cy - 13, 100, String.valueOf(cfg.reconnectMinutes));

            this.addDrawableChild(ButtonWidget.builder(txtPay(), b -> { cfg.autoPay = !cfg.autoPay; b.setMessage(txtPay()); }).dimensions(L, cy + 7, 150, 17).build());
            this.addDrawableChild(ButtonWidget.builder(txtFmt(), b -> { cfg.useShortPayFormat = !cfg.useShortPayFormat; b.setMessage(txtFmt()); }).dimensions(R, cy + 7, 150, 17).build());
            this.addDrawableChild(ButtonWidget.builder(txtAura(), b -> { mod.enabled = !mod.enabled; b.setMessage(txtAura()); }).dimensions(L, cy + 26, 150, 17).build());
            this.addDrawableChild(ButtonWidget.builder(txtMode(), b -> { cfg.onlyWither = !cfg.onlyWither; b.setMessage(txtMode()); }).dimensions(R, cy + 26, 150, 17).build());
            this.addDrawableChild(ButtonWidget.builder(txtHud(), b -> { cfg.showHud = !cfg.showHud; b.setMessage(txtHud()); }).dimensions(L, cy + 45, 150, 17).build());
            this.addDrawableChild(ButtonWidget.builder(txtNoRender(), b -> {
                cfg.noRender = !cfg.noRender; cfg.save();
                mod.optionsDirty = true;
                mod.syncPerformanceOptions(MinecraftClient.getInstance());
                b.setMessage(txtNoRender());
            }).dimensions(R, cy + 45, 150, 17).build());

            this.addDrawableChild(ButtonWidget.builder(txtBoost(), b -> {
                cfg.boostFps = !cfg.boostFps; cfg.save();
                mod.optionsDirty = true;
                mod.syncPerformanceOptions(MinecraftClient.getInstance());
                b.setMessage(txtBoost());
            }).dimensions(L, cy + 64, 150, 17).build());
            this.addDrawableChild(ButtonWidget.builder(txtFpsCap(), b -> {
                if (cfg.targetFps < 60) cfg.targetFps = 60;
                else if (cfg.targetFps < 120) cfg.targetFps = 120;
                else if (cfg.targetFps < 260) cfg.targetFps = 260;
                else cfg.targetFps = 30;
                cfg.save();
                mod.optionsDirty = true;
                mod.syncPerformanceOptions(MinecraftClient.getInstance());
                b.setMessage(txtFpsCap());
            }).dimensions(R, cy + 64, 150, 17).build());

            this.addDrawableChild(ButtonWidget.builder(txtHome(), b -> { cfg.autoHome = !cfg.autoHome; b.setMessage(txtHome()); }).dimensions(L, cy + 83, 150, 17).build());
            this.addDrawableChild(ButtonWidget.builder(txtRecon(), b -> { cfg.autoReconnect = !cfg.autoReconnect; b.setMessage(txtRecon()); }).dimensions(R, cy + 83, 150, 17).build());

            this.addDrawableChild(ButtonWidget.builder(Text.literal("📍 /set").formatted(Formatting.GREEN), b -> {
                if (this.client != null && this.client.player != null) mod.setHomePosition(this.client.player);
            }).dimensions(L, cy + 103, 74, 19).build());
            this.addDrawableChild(ButtonWidget.builder(Text.literal("💸 Test").formatted(Formatting.AQUA), b -> {
                saveInputs();
                if (this.client != null && this.client.player != null) {
                    double mn = Math.min(cfg.payMin, cfg.payMax), mx = Math.max(cfg.payMin, cfg.payMax);
                    mod.executePayCommand(this.client.player, mn + mod.rng.nextDouble() * (mx - mn));
                }
            }).dimensions(L + 78, cy + 103, 75, 19).build());
            this.addDrawableChild(ButtonWidget.builder(Text.literal("🔄 Reset").formatted(Formatting.YELLOW), b -> mod.resetSessionStats()).dimensions(L + 157, cy + 103, 75, 19).build());
            this.addDrawableChild(ButtonWidget.builder(Text.literal("✔ LƯU").formatted(Formatting.GREEN, Formatting.BOLD), b -> this.close()).dimensions(L + 236, cy + 103, 74, 19).build());
        }

        private TextFieldWidget addField(int x, int y, int w, String val) {
            TextFieldWidget f = new TextFieldWidget(this.textRenderer, x, y, w, 16, Text.empty());
            f.setMaxLength(32); f.setText(val); return this.addDrawableChild(f);
        }
        private Text txtPay() { return Text.literal("Auto Pay: " + (cfg.autoPay ? "BẬT ✔" : "TẮT ✖")).formatted(cfg.autoPay ? Formatting.GREEN : Formatting.RED); }
        private Text txtFmt() { return Text.literal("Kiểu lệnh: " + (cfg.useShortPayFormat ? "32.5M (Gọn)" : "Số nguyên")).formatted(Formatting.AQUA); }
        private Text txtAura() { return Text.literal("AutoClick (Z): " + (mod.enabled ? "BẬT ✔" : "TẮT ✖")).formatted(mod.enabled ? Formatting.GREEN : Formatting.RED); }
        private Text txtMode() { return Text.literal("Mục tiêu: " + (cfg.onlyWither ? "Chỉ Wither" : "Mọi Quái")).formatted(Formatting.GOLD); }
        private Text txtHud() { return Text.literal("Bảng HUD: " + (cfg.showHud ? "HIỆN ✔" : "ẨN ✖")).formatted(cfg.showHud ? Formatting.GREEN : Formatting.GRAY); }
        private Text txtNoRender() { return Text.literal("VPS NoRender: " + (cfg.noRender ? "BẬT ✔" : "TẮT ✖")).formatted(cfg.noRender ? Formatting.LIGHT_PURPLE : Formatting.GRAY); }
        private Text txtBoost() { return Text.literal("🚀 Boost FPS: " + (cfg.boostFps ? "BẬT ✔" : "TẮT ✖")).formatted(cfg.boostFps ? Formatting.GREEN : Formatting.GRAY); }
        private Text txtFpsCap() { return Text.literal("⚡ Mức FPS: " + (cfg.targetFps >= 260 ? "MAX" : cfg.targetFps)).formatted(Formatting.AQUA); }
        private Text txtHome() { return Text.literal("Auto Home: " + (cfg.autoHome ? "BẬT ✔" : "TẮT ✖")).formatted(cfg.autoHome ? Formatting.GREEN : Formatting.RED); }
        private Text txtRecon() { return Text.literal("Auto Vô Lại: " + (cfg.autoReconnect ? "BẬT ✔" : "TẮT ✖")).formatted(cfg.autoReconnect ? Formatting.GREEN : Formatting.RED); }

        private void saveInputs() {
            if (targetF != null) cfg.payTarget = targetF.getText().trim();
            if (trigF != null) cfg.payTrigger = parseMoneyInput(trigF.getText(), cfg.payTrigger);
            if (minF != null) cfg.payMin = parseMoneyInput(minF.getText(), cfg.payMin);
            if (maxF != null) cfg.payMax = parseMoneyInput(maxF.getText(), cfg.payMax);
            if (homeCmdF != null && !homeCmdF.getText().isBlank()) cfg.homeCmd = homeCmdF.getText().trim().replaceFirst("^/", "");
            if (homeMinF != null && !homeMinF.getText().isBlank()) {
                try {
                    String[] parts = homeMinF.getText().trim().replaceAll("[^0-9\\-]", "").split("-");
                    if (parts.length >= 2 && !parts[0].isEmpty() && !parts[1].isEmpty()) {
                        int a = MathHelper.clamp(Integer.parseInt(parts[0]), 1, 1440);
                        int b = MathHelper.clamp(Integer.parseInt(parts[1]), 1, 1440);
                        cfg.autoHomeMinMinutes = Math.min(a, b);
                        cfg.autoHomeMaxMinutes = Math.max(a, b);
                    } else if (parts.length == 1 && !parts[0].isEmpty()) {
                        int v = MathHelper.clamp(Integer.parseInt(parts[0]), 1, 1440);
                        cfg.autoHomeMinMinutes = v;
                        cfg.autoHomeMaxMinutes = v;
                    }
                    mod.currentHomeDelayMs = mod.rollHomeDelayMs();
                } catch (Exception ignored) {}
            }
            if (reconMinF != null && !reconMinF.getText().isBlank()) {
                try { cfg.reconnectMinutes = MathHelper.clamp(Integer.parseInt(reconMinF.getText().trim().replaceAll("[^0-9]", "")), 1, 120); } catch (Exception ignored) {}
            }
            cfg.save();
        }
        @Override public void close() { saveInputs(); super.close(); }
        @Override public void renderBackground(DrawContext ctx, int mx, int my, float d) {
            ctx.fill(0, 0, this.width, this.height, cfg.noRender ? 0xFF05070B : 0xA805070B);
            int cx = this.width / 2, cy = this.height / 2, x1 = cx - 170, y1 = cy - 122, x2 = cx + 170, y2 = cy + 128;
            ctx.fill(x1 - 2, y1 - 2, x2 + 2, y2 + 2, 0xFF00E5FF);
            ctx.fill(x1, y1, x2, y2, 0xF210141F);
            ctx.fill(x1, y1, x2, y1 + 24, 0xFF182032);
            ctx.fill(x1, y1 + 24, x2, y1 + 25, 0xFF00E5FF);
        }
        @Override public void render(DrawContext ctx, int mx, int my, float d) {
            super.render(ctx, mx, my, d);
            int cx = this.width / 2, cy = this.height / 2, L = cx - 155, R = cx + 5;
            String title = "⚡ WITHER AUTO-CLICK & VPS PANEL ⚡";
            ctx.drawTextWithShadow(this.textRenderer, Text.literal(title).formatted(Formatting.AQUA, Formatting.BOLD), cx - this.textRenderer.getWidth(title) / 2, cy - 114, 0x00E5FF);
            String st = "Số dư: $" + formatMoney(mod.currentBalance) + "/$" + formatMoney(cfg.payTrigger) + " | Đã Pay: $" + formatMoney(mod.totalPaidMoney);
            ctx.drawTextWithShadow(this.textRenderer, Text.literal(st), cx - this.textRenderer.getWidth(st) / 2, cy - 94, 0x69F0AE);
            ctx.drawTextWithShadow(this.textRenderer, Text.literal("👤 Tên người nhận (/pay):"), L, cy - 81, 0xB0BEC5);
            ctx.drawTextWithShadow(this.textRenderer, Text.literal("🎯 Mốc Số Dư (VD: 35M):"), R, cy - 81, 0xB0BEC5);
            ctx.drawTextWithShadow(this.textRenderer, Text.literal("⬇ Pay Tối Thiểu (VD: 30M):"), L, cy - 52, 0xB0BEC5);
            ctx.drawTextWithShadow(this.textRenderer, Text.literal("⬆ Pay Tối Đa (VD: 35M):"), R, cy - 52, 0xB0BEC5);
            ctx.drawTextWithShadow(this.textRenderer, Text.literal("🏠 Lệnh home:"), L, cy - 23, 0xB0BEC5);
            ctx.drawTextWithShadow(this.textRenderer, Text.literal("⏳ Home (p):"), L + 105, cy - 23, 0xB0BEC5);
            ctx.drawTextWithShadow(this.textRenderer, Text.literal("🔁 Vô lại (p):"), L + 210, cy - 23, 0xB0BEC5);
        }
    }

    public static class ModConfig {
        private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
        private static final File FILE = new File(FabricLoader.getInstance().getConfigDir().toFile(), "wither_aura_v11.json");
        public boolean onlyWither = true, autoSword = true, panicPlayer = false, silentMode = false, showHud = true, autoPay = true, useShortPayFormat = true, noRender = false, boostFps = true, autoHome = true, homePosSet = false, autoReconnect = true;
        public String payTarget = "", homeCmd = "home 1";
        public double payTrigger = 35e6, payMin = 30e6, payMax = 35e6, panicRadius = 15.0, homeX = 0.0, homeY = 0.0, homeZ = 0.0;
        public float minHealth = 6.0f;
        public int minAttackJitterMs = 18, maxAttackJitterMs = 70, minReactMs = 25, maxReactMs = 75, minDurability = 12, autoHomeMinMinutes = 8, autoHomeMaxMinutes = 12, reconnectMinutes = 5, targetFps = 60;

        public static ModConfig load() {
            if (FILE.exists()) {
                try (FileReader r = new FileReader(FILE)) {
                    ModConfig c = GSON.fromJson(r, ModConfig.class);
                    if (c != null) {
                        if (c.autoHomeMinMinutes <= 0) c.autoHomeMinMinutes = 8;
                        if (c.autoHomeMaxMinutes < c.autoHomeMinMinutes) c.autoHomeMaxMinutes = Math.max(12, c.autoHomeMinMinutes);
                        if (c.reconnectMinutes <= 0) c.reconnectMinutes = 5;
                        if (c.targetFps < 30 || c.targetFps > 260) c.targetFps = 60;
                        return c;
                    }
                } catch (Exception ignored) {}
            }
            ModConfig c = new ModConfig(); c.save(); return c;
        }
        public void save() { try (FileWriter w = new FileWriter(FILE)) { GSON.toJson(this, w); } catch (Exception ignored) {} }
    }
}
