package com.goldgem;

import com.mojang.brigadier.Command;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.world.scores.PlayerTeam;

import java.util.*;

public class GoldGemMod implements ModInitializer {
    public static final Random R = new Random();
    static final Identifier HEART_ID = Identifier.fromNamespaceAndPath("goldgem", "hearts");
    static final long MARK_CD_TICKS = 240000L;      // 10 minecraft days
    static final long RAYLER_CD_MS = 3L * 60 * 60 * 1000;
    static final long BLITZ_CD_MS = 5L * 60 * 1000;
    static final double CERTAIN_STATE = 0.10;       // fixed, never changes
    static final double ICHOR = 0.005;
    static final int MAX_EXTRA_HEARTS = 10;
    static final int BEAM_RADIUS = 40, BEAM_LEN = 110, BEAM_TICKS = 300;

    static long TICK = 0;
    static boolean guard = false;

    static final class St {
        boolean active, prevSwing, prevSneak;
        int hearts, streak, applePrev, sel;
        long overStart = -1, lastLadder = -100, lastWarn = -100;
        long lastBlitz = 0, lastRayler = 0;
    }
    static final Map<UUID, St> S = new HashMap<>();
    static final Map<UUID, LinkedHashMap<UUID, Long>> MARKS = new HashMap<>();
    static final Map<UUID, String> NAMES = new HashMap<>();
    static final Map<UUID, Object[]> GLOW = new HashMap<>(); // victim -> {expiryTick, prevTeamName}

    record Task(long at, Runnable r) {}
    static final List<Task> TASKS = new ArrayList<>();
    static void later(int delay, Runnable r) { TASKS.add(new Task(TICK + delay, r)); }

    record Frozen(Projectile e, UUID holder, Vec3 pos) {}
    static final Map<UUID, Frozen> FROZEN = new HashMap<>();

    static final class Beam { ServerLevel l; ServerPlayer owner; Vec3 o, d, u, v; int age, slice; }
    static final List<Beam> BEAMS = new ArrayList<>();
    static final List<double[]> DISK = new ArrayList<>();
    static final double STEP = 0.7;

    @Override
    public void onInitialize() {
        for (double a = -BEAM_RADIUS; a <= BEAM_RADIUS; a += STEP)
            for (double b = -BEAM_RADIUS; b <= BEAM_RADIUS; b += STEP)
                if (a * a + b * b <= BEAM_RADIUS * BEAM_RADIUS) DISK.add(new double[]{a, b});

        CommandRegistrationCallback.EVENT.register((disp, access, env) ->
            disp.register(Commands.literal("goldgem")
                .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                .executes(ctx -> {
                    ServerPlayer p = ctx.getSource().getPlayerOrException();
                    ItemStack g = makeGem();
                    if (!p.getInventory().add(g)) drop(lv(p), p.position(), g);
                    ctx.getSource().sendSuccess(() -> Component.literal("The Gold Gem answers.").withStyle(ChatFormatting.GOLD), false);
                    return Command.SINGLE_SUCCESS;
                })));

        ServerTickEvents.END_SERVER_TICK.register(this::tick);

        ServerMessageEvents.ALLOW_CHAT_MESSAGE.register((msg, sender, params) -> {
            String txt = msg.signedContent();
            if (txt == null) return true;
            txt = txt.trim();
            if (!txt.endsWith("*") || !active(sender)) return true;
            final String name = txt.substring(0, txt.length() - 1).trim();
            lv(sender).getServer().execute(() -> mark(sender, name));
            return false;
        });

        UseItemCallback.EVENT.register((player, level, hand) -> {
            if (level.isClientSide() || !(player instanceof ServerPlayer sp) || hand != InteractionHand.MAIN_HAND) return InteractionResult.PASS;
            ItemStack main = sp.getMainHandItem();
            if (tagged(main, Items.COMPASS, "gg_compass") && active(sp)) { compassUse(sp); return InteractionResult.SUCCESS; }
            if (main.isEmpty() && sp.isShiftKeyDown() && active(sp)) tryRayler(sp);
            return InteractionResult.PASS;
        });
        UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
            if (!level.isClientSide() && player instanceof ServerPlayer sp && hand == InteractionHand.MAIN_HAND
                && sp.getMainHandItem().isEmpty() && sp.isShiftKeyDown() && active(sp)) tryRayler(sp);
            return InteractionResult.PASS;
        });

        ServerLivingEntityEvents.ALLOW_DAMAGE.register((entity, source, amount) -> {
            if (entity instanceof ServerPlayer v && active(v) && source.getDirectEntity() instanceof Projectile pr && pr.getOwner() != v) return false;
            return true;
        });

        ServerLivingEntityEvents.AFTER_DAMAGE.register((entity, source, base, taken, blocked) -> {
            if (guard || blocked) return;
            if (!(source.getEntity() instanceof ServerPlayer atk) || !(entity instanceof ServerPlayer v) || atk == v || !active(atk)) return;
            ServerLevel l = lv(v);
            if (R.nextDouble() < CERTAIN_STATE) {
                hurt(v, l, source, taken);
                Fx.starBurst(l, v.getX(), v.getY() + v.getBbHeight() / 2, v.getZ(), 1.0);
            }
            if (R.nextDouble() < ICHOR) ichor(v, l);
        });

        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            if (entity instanceof ServerPlayer dead) {
                St sd = S.get(dead.getUUID());
                if (sd != null) { sd.hearts = 0; sd.streak = 0; applyHearts(dead, sd, false); }
            }
            if (entity instanceof ServerPlayer dead && source.getEntity() instanceof ServerPlayer k && k != dead && active(k)) {
                St sk = st(k);
                sk.hearts = Math.min(MAX_EXTRA_HEARTS, sk.hearts + 1);
                sk.streak++;
                ServerLevel l = lv(k);
                if (sk.streak >= 3) {
                    sk.hearts = 0; sk.streak = 0;   // Gluttony
                    Fx.supernova(l, k.getX(), k.getY() + 1, k.getZ(), 4);
                    k.displayClientMessage(Component.literal("Gluttony devours your hearts.").withStyle(ChatFormatting.GOLD), true);
                } else {
                    Fx.starBurst(l, k.getX(), k.getY() + 1, k.getZ(), 1.5);
                    k.heal(2f);
                }
                applyHearts(k, sk, true);
            }
        });

        ServerPlayConnectionEvents.DISCONNECT.register((h, server) -> {
            ServerPlayer p = h.getPlayer();
            releaseFrozen(p.getUUID(), false);
        });
    }

    // ---------- helpers ----------
    static ServerLevel lv(ServerPlayer p) { return (ServerLevel) p.level(); }
    static St st(ServerPlayer p) { return S.computeIfAbsent(p.getUUID(), k -> new St()); }
    static boolean active(ServerPlayer p) { return isGem(p.getOffhandItem()); }
    static boolean tagged(ItemStack s, Item base, String key) {
        if (!s.is(base)) return false;
        CustomData cd = s.get(DataComponents.CUSTOM_DATA);
        return cd != null && cd.copyTag().contains(key);
    }
    static boolean isGem(ItemStack s) { return tagged(s, Items.GOLD_INGOT, "gold_gem"); }
    static ItemStack makeGem() {
        ItemStack s = new ItemStack(Items.GOLD_INGOT);
        CompoundTag t = new CompoundTag();
        t.putBoolean("gold_gem", true);
        s.set(DataComponents.CUSTOM_DATA, CustomData.of(t));
        s.set(DataComponents.CUSTOM_NAME, Component.literal("GOLD GEM").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD));
        s.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);
        return s;
    }
    static ItemStack makeCompass() {
        ItemStack s = new ItemStack(Items.COMPASS);
        CompoundTag t = new CompoundTag();
        t.putBoolean("gg_compass", true);
        s.set(DataComponents.CUSTOM_DATA, CustomData.of(t));
        s.set(DataComponents.CUSTOM_NAME, Component.literal("Compass of the Beast").withStyle(ChatFormatting.GOLD));
        s.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);
        return s;
    }
    static void drop(ServerLevel l, Vec3 pos, ItemStack s) {
        ItemEntity ie = new ItemEntity(l, pos.x, pos.y + 0.5, pos.z, s);
        ie.setPickUpDelay(30);
        l.addFreshEntity(ie);
    }
    static void hurt(LivingEntity e, ServerLevel l, DamageSource src, float amt) {
        boolean old = guard;
        guard = true;
        try { e.invulnerableTime = 0; e.hurtServer(l, src, amt); } finally { guard = old; }
    }
    static LivingEntity rayTarget(ServerPlayer p, double range, boolean playersOnly) {
        Vec3 eye = p.getEyePosition(), end = eye.add(p.getLookAngle().scale(range));
        LivingEntity best = null; double bd = Double.MAX_VALUE;
        for (LivingEntity e : lv(p).getEntitiesOfClass(LivingEntity.class, new AABB(eye, end).inflate(2))) {
            if (e == p || !e.isAlive()) continue;
            if (playersOnly && !(e instanceof ServerPlayer)) continue;
            if (e instanceof ServerPlayer sp && sp.isSpectator()) continue;
            Optional<Vec3> hit = e.getBoundingBox().inflate(0.4).clip(eye, end);
            if (hit.isPresent()) {
                double d = eye.distanceToSqr(hit.get());
                if (d < bd) { bd = d; best = e; }
            }
        }
        return best;
    }
    static boolean protectedBlock(BlockState s) {
        return s.is(Blocks.BEDROCK) || s.is(Blocks.BARRIER) || s.is(Blocks.NETHER_PORTAL) || s.is(Blocks.END_PORTAL)
            || s.is(Blocks.END_GATEWAY) || s.is(Blocks.END_PORTAL_FRAME);
    }
    static void applyHearts(ServerPlayer p, St s, boolean on) {
        AttributeInstance a = p.getAttribute(Attributes.MAX_HEALTH);
        if (a == null) return;
        a.removeModifier(HEART_ID);
        if (on && s.hearts > 0) a.addTransientModifier(new AttributeModifier(HEART_ID, s.hearts * 2.0, AttributeModifier.Operation.ADD_VALUE));
        if (p.getHealth() > p.getMaxHealth()) p.setHealth(p.getMaxHealth());
    }

    // ---------- main tick ----------
    void tick(MinecraftServer server) {
        TICK++;
        if (!TASKS.isEmpty()) {
            List<Task> due = new ArrayList<>();
            for (Iterator<Task> it = TASKS.iterator(); it.hasNext();) { Task t = it.next(); if (t.at() <= TICK) { due.add(t); it.remove(); } }
            for (Task t : due) { try { t.r().run(); } catch (Exception ex) { ex.printStackTrace(); } }
        }
        for (ServerPlayer p : new ArrayList<>(server.getPlayerList().getPlayers())) {
            St s = st(p);
            boolean now = active(p);
            if (now && !s.active) activate(p, s);
            if (!now && s.active) deactivate(p, s);
            if (!now && TICK % 10 == 0) removeCompasses(p);
            if (now) tickActive(p, s);
        }
        tickFrozen(server);
        tickBeams();
        if (TICK % 20 == 0) tickGlow(server);
    }

    void activate(ServerPlayer p, St s) {
        s.active = true;
        s.applePrev = countApples(p);
        applyHearts(p, s, true);
        LinkedHashMap<UUID, Long> m = MARKS.get(p.getUUID());
        if (m != null && !m.isEmpty()) giveCompass(p);
        Fx.activate(lv(p), p);
    }
    void deactivate(ServerPlayer p, St s) {
        s.active = false;
        applyHearts(p, s, false);
        releaseFrozen(p.getUUID(), true);
        removeCompasses(p);
        Fx.deactivate(lv(p), p);
    }

    void tickActive(ServerPlayer p, St s) {
        ServerLevel l = lv(p);
        Fx.aura(l, p, TICK);
        // Midas Touch
        int cnt = countApples(p);
        if (cnt > s.applePrev) {
            int n = cnt - s.applePrev, gold = 0, ench = 0;
            removeApples(p, n);
            for (int i = 0; i < n; i++) { if (R.nextDouble() < 0.03) ench++; else gold++; }
            if (gold > 0) give(p, new ItemStack(Items.GOLDEN_APPLE, gold));
            if (ench > 0) give(p, new ItemStack(Items.ENCHANTED_GOLDEN_APPLE, ench));
            Fx.p(l, Fx.GOLD_BIG, p.getX(), p.getY() + 1.2, p.getZ(), 25, 0.5, 0.5, 0.5, 0.05);
            Fx.snd(l, p.getX(), p.getY(), p.getZ(), SoundEvents.AMETHYST_BLOCK_RESONATE, 1f, 1.5f);
            cnt -= n;
        }
        s.applePrev = cnt;
        // Prophecy
        for (Projectile pr : l.getEntitiesOfClass(Projectile.class, p.getBoundingBox().inflate(7))) {
            if (pr.getOwner() == p || FROZEN.containsKey(pr.getUUID())) continue;
            if (pr.getDeltaMovement().lengthSqr() < 0.0025 || pr.distanceTo(p) > 7) continue;
            pr.setNoGravity(true);
            pr.setDeltaMovement(Vec3.ZERO);
            FROZEN.put(pr.getUUID(), new Frozen(pr, p.getUUID(), pr.position()));
            Fx.p(l, Fx.WHITE, pr.getX(), pr.getY(), pr.getZ(), 10, 0.2, 0.2, 0.2, 0.02);
            Fx.snd(l, pr.getX(), pr.getY(), pr.getZ(), SoundEvents.AMETHYST_BLOCK_CHIME, 1f, 0.5f);
        }
        // Random Misfortune
        if (R.nextInt(1800) == 0) misfortune(p, l);
        // swing / sneak transitions
        boolean sw = p.swinging;
        if (sw && !s.prevSwing) {
            ItemStack m = p.getMainHandItem();
            if (m.is(Items.GOLDEN_APPLE) || m.is(Items.ENCHANTED_GOLDEN_APPLE)) tryBlitz(p, s);
        }
        s.prevSwing = sw;
        boolean sn = p.isShiftKeyDown();
        if (sn && !s.prevSneak && p.getMainHandItem().is(Items.GOLDEN_CARROT)) tryLadder(p, s);
        s.prevSneak = sn;
    }

    static int countApples(ServerPlayer p) {
        int c = 0; Inventory inv = p.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) { ItemStack s = inv.getItem(i); if (s.is(Items.APPLE)) c += s.getCount(); }
        return c;
    }
    static void removeApples(ServerPlayer p, int n) {
        Inventory inv = p.getInventory();
        for (int i = 0; i < inv.getContainerSize() && n > 0; i++) {
            ItemStack s = inv.getItem(i);
            if (s.is(Items.APPLE)) { int t = Math.min(n, s.getCount()); s.shrink(t); n -= t; }
        }
    }
    static void give(ServerPlayer p, ItemStack s) { if (!p.getInventory().add(s) && !s.isEmpty()) drop(lv(p), p.position(), s); }
    static void giveCompass(ServerPlayer p) {
        Inventory inv = p.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) if (tagged(inv.getItem(i), Items.COMPASS, "gg_compass")) return;
        give(p, makeCompass());
    }
    static void removeCompasses(ServerPlayer p) {
        Inventory inv = p.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) if (tagged(inv.getItem(i), Items.COMPASS, "gg_compass")) inv.setItem(i, ItemStack.EMPTY);
    }

    // ---------- Ichor ----------
    static boolean utility(ItemStack s) {
        if (s.isEmpty()) return false;
        Item i = s.getItem();
        if (i instanceof BlockItem) return true; // cobweb, pressure plates, torches, chests, any placeable block
        return s.is(Items.WIND_CHARGE) || s.is(Items.SPLASH_POTION) || s.is(Items.BREEZE_ROD) || s.is(Items.EXPERIENCE_BOTTLE)
            || s.is(Items.GOLDEN_APPLE) || s.is(Items.ENCHANTED_GOLDEN_APPLE) || s.is(Items.GOLDEN_CARROT) || s.is(Items.ENDER_PEARL);
    }
    static void ichor(ServerPlayer v, ServerLevel l) {
        List<Integer> slots = new ArrayList<>();
        for (int i = 0; i < 36; i++) if (utility(v.getInventory().getItem(i))) slots.add(i); // hotbar + main only
        if (slots.isEmpty()) return;
        int slot = slots.get(R.nextInt(slots.size()));
        ItemStack s = v.getInventory().removeItemNoUpdate(slot);
        drop(l, v.position(), s);
        for (int i = 0; i < 12; i++) Fx.p(l, Fx.GOLD_BIG, v.getX(), v.getY() + 0.5 + i * 0.15, v.getZ(), 3, 0.2, 0.05, 0.2, 0.0);
        Fx.p(l, net.minecraft.core.particles.ParticleTypes.WAX_ON, v.getX(), v.getY() + 1, v.getZ(), 30, 0.5, 0.8, 0.5, 0.2);
        Fx.snd(l, v.getX(), v.getY(), v.getZ(), SoundEvents.AMETHYST_CLUSTER_BREAK, 1.5f, 0.6f);
    }

    // ---------- Prophecy ----------
    void tickFrozen(MinecraftServer server) {
        if (FROZEN.isEmpty()) return;
        Map<UUID, Integer> counts = new HashMap<>();
        for (Iterator<Map.Entry<UUID, Frozen>> it = FROZEN.entrySet().iterator(); it.hasNext();) {
            Frozen f = it.next().getValue();
            if (f.e().isRemoved()) { it.remove(); continue; }
            f.e().setDeltaMovement(Vec3.ZERO);
            f.e().setPos(f.pos());
            counts.merge(f.holder(), 1, Integer::sum);
            if (TICK % 4 == 0 && f.e().level() instanceof ServerLevel l) {
                Fx.ring(l, Fx.GOLD, f.pos().x, f.pos().y, f.pos().z, 0.4, 6, TICK * 0.3, 0);
                Fx.p(l, Fx.ROD, f.pos().x, f.pos().y, f.pos().z, 1, 0.05, 0.05, 0.05, 0);
            }
        }
        for (Map.Entry<UUID, Integer> e : counts.entrySet()) {
            St s = S.get(e.getKey());
            if (s == null) continue;
            if (e.getValue() > 20) {
                if (s.overStart < 0) s.overStart = TICK;
                if (TICK - s.overStart >= 40) { releaseFrozen(e.getKey(), true); s.overStart = -1; }
            } else s.overStart = -1;
        }
    }
    static void releaseFrozen(UUID holder, boolean burst) {
        for (Iterator<Map.Entry<UUID, Frozen>> it = FROZEN.entrySet().iterator(); it.hasNext();) {
            Frozen f = it.next().getValue();
            if (!f.holder().equals(holder)) continue;
            it.remove();
            if (f.e().isRemoved()) continue;
            if (burst && f.e().level() instanceof ServerLevel l) {
                Fx.p(l, Fx.GOLD_BIG, f.pos().x, f.pos().y, f.pos().z, 12, 0.1, 0.1, 0.1, 0.15);
                Fx.p(l, Fx.ROD, f.pos().x, f.pos().y, f.pos().z, 10, 0.1, 0.1, 0.1, 0.2);
                Fx.snd(l, f.pos().x, f.pos().y, f.pos().z, SoundEvents.AMETHYST_BLOCK_BREAK, 0.8f, 1.6f);
            }
            f.e().discard();
        }
    }

    // ---------- Random Misfortune ----------
    void misfortune(ServerPlayer p, ServerLevel l) {
        final double cx = p.getX(), cy = p.getY(), cz = p.getZ();
        Fx.snd(l, cx, cy, cz, SoundEvents.BEACON_POWER_SELECT, 2f, 0.5f);
        for (int i = 0; i < 30; i++) {
            final double r = 20.0 * (30 - i) / 30.0 + 1;
            later(i, () -> { Fx.ring(l, Fx.WHITE, p.getX(), cy + 0.2, p.getZ(), r, 70, TICK * 0.05, 0); Fx.ring(l, Fx.ROD, p.getX(), cy + 0.2, p.getZ(), r, 35, 0, 0.05); });
        }
        later(30, () -> {
            List<ServerPlayer> t = new ArrayList<>();
            for (ServerPlayer o : l.getServer().getPlayerList().getPlayers())
                if (o != p && o.level() == l && o.distanceTo(p) <= 20 && !o.isSpectator()) t.add(o);
            if (t.isEmpty()) return;
            var pool = new ArrayList<>(List.of(MobEffects.BLINDNESS, MobEffects.SLOWNESS, MobEffects.WEAKNESS, MobEffects.NAUSEA,
                MobEffects.MINING_FATIGUE, MobEffects.HUNGER, MobEffects.DARKNESS, MobEffects.POISON));
            int per = Math.max(1, 8 / t.size());
            for (ServerPlayer v : t) {
                float dmg = 0.5f + R.nextFloat() * 9.5f;
                hurt(v, l, l.damageSources().magic(), dmg);
                Collections.shuffle(pool);
                for (int i = 0; i < per && i < pool.size(); i++) v.addEffect(new MobEffectInstance(pool.get(i), 400, 0));
                Fx.supernova(l, v.getX(), v.getY() + 1, v.getZ(), 3);
            }
        });
    }

    // ---------- Mark of the Beast ----------
    static void mark(ServerPlayer holder, String name) {
        MinecraftServer server = lv(holder).getServer();
        ServerPlayer v = server.getPlayerList().getPlayerByName(name);
        if (v == null || v == holder) { holder.displayClientMessage(Component.literal("No such soul.").withStyle(ChatFormatting.GRAY), true); return; }
        LinkedHashMap<UUID, Long> m = MARKS.computeIfAbsent(holder.getUUID(), k -> new LinkedHashMap<>());
        Long last = m.get(v.getUUID());
        if (last != null && TICK - last < MARK_CD_TICKS) {
            long left = (MARK_CD_TICKS - (TICK - last)) / 20 / 60;
            holder.displayClientMessage(Component.literal("Mark on cooldown: " + left + " min").withStyle(ChatFormatting.GOLD), true);
            return;
        }
        m.put(v.getUUID(), TICK);
        NAMES.put(v.getUUID(), v.getGameProfile().name());
        v.addEffect(new MobEffectInstance(MobEffects.GLOWING, 6000, 0, false, false));
        ServerScoreboard sb = server.getScoreboard();
        PlayerTeam gold = sb.getPlayerTeam("gg_gold");
        if (gold == null) gold = sb.addPlayerTeam("gg_gold");
        gold.setColor(ChatFormatting.GOLD);
        PlayerTeam prev = v.getTeam();
        GLOW.put(v.getUUID(), new Object[]{TICK + 6000, prev == null ? null : prev.getName()});
        sb.addPlayerToTeam(v.getScoreboardName(), gold);
        giveCompass(holder);
        ServerLevel l = lv(v);
        Fx.snd(l, v.getX(), v.getY(), v.getZ(), SoundEvents.BELL_RESONATE, 1.2f, 0.4f);
        for (int i = 0; i < 40; i++) {
            later(i, () -> {
                double cy = v.getY() + v.getBbHeight() + 1.2;
                for (int k = -10; k <= 10; k++) {
                    double x = k / 10.0 * 0.9, y = 0.4 * (1 - (k / 10.0) * (k / 10.0));
                    double a = Math.toRadians(v.getYRot());
                    Fx.p(l, Fx.GOLD, v.getX() + Math.cos(a) * x, cy + y, v.getZ() + Math.sin(a) * x, 1, 0, 0, 0, 0);
                    Fx.p(l, Fx.GOLD, v.getX() + Math.cos(a) * x, cy - y, v.getZ() + Math.sin(a) * x, 1, 0, 0, 0, 0);
                }
                Fx.ring(l, Fx.ROD, v.getX(), cy, v.getZ(), 0.15, 5, TICK, 0);
            });
        }
        holder.displayClientMessage(Component.literal("Marked: " + v.getGameProfile().name()).withStyle(ChatFormatting.GOLD), true);
    }
    void tickGlow(MinecraftServer server) {
        for (Iterator<Map.Entry<UUID, Object[]>> it = GLOW.entrySet().iterator(); it.hasNext();) {
            var e = it.next();
            if ((Long) e.getValue()[0] > TICK) continue;
            it.remove();
            ServerPlayer v = server.getPlayerList().getPlayer(e.getKey());
            if (v == null) continue;
            ServerScoreboard sb = server.getScoreboard();
            sb.removePlayerFromTeam(v.getScoreboardName());
            String pn = (String) e.getValue()[1];
            if (pn != null) { PlayerTeam pt = sb.getPlayerTeam(pn); if (pt != null) sb.addPlayerToTeam(v.getScoreboardName(), pt); }
        }
    }
    static void compassUse(ServerPlayer p) {
        MinecraftServer server = lv(p).getServer();
        LinkedHashMap<UUID, Long> m = MARKS.get(p.getUUID());
        List<ServerPlayer> online = new ArrayList<>();
        if (m != null) for (UUID u : m.keySet()) { ServerPlayer o = server.getPlayerList().getPlayer(u); if (o != null) online.add(o); }
        if (online.isEmpty()) { p.displayClientMessage(Component.literal("No marked soul is present.").withStyle(ChatFormatting.GRAY), true); return; }
        St s = st(p);
        s.sel = Math.floorMod(s.sel, online.size());
        if (!p.isShiftKeyDown()) {
            s.sel = (s.sel + 1) % online.size();
            ServerPlayer t = online.get(s.sel);
            p.displayClientMessage(Component.literal("Target: " + t.getGameProfile().name() + "  (sneak + use to teleport)").withStyle(ChatFormatting.GOLD), true);
            return;
        }
        ServerPlayer t = online.get(s.sel);
        if (t.level() != p.level()) { p.displayClientMessage(Component.literal("Target is in another dimension.").withStyle(ChatFormatting.GRAY), true); return; }
        ServerLevel l = lv(p);
        Fx.supernova(l, p.getX(), p.getY() + 1, p.getZ(), 3);
        p.connection.teleport(t.getX(), t.getY(), t.getZ(), p.getYRot(), p.getXRot());
        Fx.supernova(l, t.getX(), t.getY() + 1, t.getZ(), 3);
    }

    // ---------- Rayler ----------
    static void tryRayler(ServerPlayer p) {
        St s = st(p);
        long now = System.currentTimeMillis();
        if (now - s.lastRayler < RAYLER_CD_MS) {
            if (TICK - s.lastWarn > 20) { s.lastWarn = TICK; p.displayClientMessage(Component.literal("Rayler: " + (RAYLER_CD_MS - (now - s.lastRayler)) / 60000 + " min remaining").withStyle(ChatFormatting.GOLD), true); }
            return;
        }
        s.lastRayler = now;
        ServerLevel l = lv(p);
        Fx.snd(l, p.getX(), p.getY(), p.getZ(), SoundEvents.ENDER_DRAGON_GROWL, 4f, 0.5f);
        for (int i = 0; i < 40; i++) {
            final int k = i;
            later(i, () -> {
                if (!p.isAlive()) return;
                Vec3 hand = p.getEyePosition().add(p.getLookAngle().scale(1.2)).add(0, -0.3, 0);
                double R0 = 5.0 * (1 - k / 40.0) + 0.2;
                for (int j = 0; j < 14; j++) {
                    double th = Math.acos(2 * R.nextDouble() - 1), ph = 2 * Math.PI * R.nextDouble();
                    Fx.p(l, j % 2 == 0 ? Fx.ROD : Fx.GOLD_BIG, hand.x + R0 * Math.sin(th) * Math.cos(ph), hand.y + R0 * Math.cos(th), hand.z + R0 * Math.sin(th) * Math.sin(ph), 1, 0, 0, 0, 0);
                }
                Fx.p(l, Fx.WHITE, hand.x, hand.y, hand.z, 4, 0.1, 0.1, 0.1, 0);
                Fx.ring(l, Fx.GOLD, p.getX(), p.getY() + 0.1, p.getZ(), 8 - k * 0.15, 40, k * 0.2, 0);
                if (k % 8 == 0) { Fx.snd(l, p.getX(), p.getY(), p.getZ(), SoundEvents.AMETHYST_BLOCK_RESONATE, 2f, 0.5f + k / 40f); distort(l, p, 60); }
            });
        }
        later(40, () -> fireBeam(p, l));
    }
    static void distort(ServerLevel l, ServerPlayer src, double range) {
        for (ServerPlayer o : l.getServer().getPlayerList().getPlayers())
            if (o != src && o.level() == l && o.distanceTo(src) < range) o.addEffect(new MobEffectInstance(MobEffects.NAUSEA, 200, 0, false, false));
    }
    static void fireBeam(ServerPlayer p, ServerLevel l) {
        if (!p.isAlive()) return;
        Beam b = new Beam();
        b.l = l; b.owner = p;
        b.d = p.getLookAngle().normalize();
        b.o = p.getEyePosition().add(b.d.scale(1.5));
        Vec3 up = Math.abs(b.d.y) > 0.99 ? new Vec3(1, 0, 0) : new Vec3(0, 1, 0);
        b.u = b.d.cross(up).normalize();
        b.v = b.d.cross(b.u).normalize();
        BEAMS.add(b);
        Fx.snd(l, p.getX(), p.getY(), p.getZ(), SoundEvents.WARDEN_SONIC_BOOM, 5f, 0.5f);
        Fx.snd(l, p.getX(), p.getY(), p.getZ(), SoundEvents.BEACON_ACTIVATE, 5f, 0.4f);
        Fx.p(l, net.minecraft.core.particles.ParticleTypes.SONIC_BOOM, b.o.x, b.o.y, b.o.z, 1, 0, 0, 0, 0);
    }
    void tickBeams() {
        for (Iterator<Beam> it = BEAMS.iterator(); it.hasNext();) {
            Beam b = it.next();
            b.age++;
            ServerLevel l = b.l;
            if (b.age > BEAM_TICKS) { Fx.snd(l, b.o.x, b.o.y, b.o.z, SoundEvents.BEACON_DEACTIVATE, 5f, 0.4f); it.remove(); continue; }
            for (int k = 0; k < 2; k++) {
                double sdist = b.slice * STEP;
                if (sdist > BEAM_LEN) break;
                Vec3 c = b.o.add(b.d.scale(sdist));
                for (double[] ab : DISK) {
                    BlockPos pos = BlockPos.containing(c.x + b.u.x * ab[0] + b.v.x * ab[1], c.y + b.u.y * ab[0] + b.v.y * ab[1], c.z + b.u.z * ab[0] + b.v.z * ab[1]);
                    if (!l.isInWorldBounds(pos) || !l.hasChunkAt(pos)) continue;
                    BlockState st = l.getBlockState(pos);
                    if (st.isAir() || protectedBlock(st)) continue;
                    l.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS | 16);
                }
                b.slice++;
            }
            double front = Math.min(BEAM_LEN, b.slice * STEP);
            // damage over time
            Vec3 far = b.o.add(b.d.scale(front));
            AABB box = new AABB(b.o, far).inflate(BEAM_RADIUS + 1);
            for (LivingEntity e : l.getEntitiesOfClass(LivingEntity.class, box)) {
                if (e == b.owner || !e.isAlive()) continue;
                Vec3 r = e.position().add(0, e.getBbHeight() / 2, 0).subtract(b.o);
                double along = r.dot(b.d);
                if (along < -1 || along > front) continue;
                if (r.subtract(b.d.scale(along)).length() > BEAM_RADIUS) continue;
                hurt(e, l, l.damageSources().playerAttack(b.owner), 6f);
            }
            // visuals
            for (double s = 0; s <= front; s += 2) {
                Vec3 c = b.o.add(b.d.scale(s));
                Fx.p(l, Fx.ROD, c.x, c.y, c.z, 3, 0.5, 0.5, 0.5, 0.02);
                Fx.p(l, Fx.GOLD_BIG, c.x, c.y, c.z, 2, 0.8, 0.8, 0.8, 0);
                double a = b.age * 0.5 + s * 0.3;
                for (int h = 0; h < 2; h++) {
                    double aa = a + h * Math.PI;
                    Vec3 hp = c.add(b.u.scale(Math.cos(aa) * 3.5)).add(b.v.scale(Math.sin(aa) * 3.5));
                    Fx.p(l, Fx.WHITE, hp.x, hp.y, hp.z, 1, 0, 0, 0, 0);
                }
            }
            for (int k = 1; k <= 5; k++) {
                double s = (((b.age * 1.5 + k * 22) % BEAM_LEN));
                if (s > front) continue;
                Vec3 c = b.o.add(b.d.scale(s));
                for (int i = 0; i < 36; i++) {
                    double a = i * Math.PI / 18;
                    double rr = 12;
                    Vec3 pt = c.add(b.u.scale(Math.cos(a) * rr)).add(b.v.scale(Math.sin(a) * rr));
                    Fx.p(l, Fx.ROD, pt.x, pt.y, pt.z, 1, 0, 0, 0, 0);
                }
            }
            Fx.p(l, net.minecraft.core.particles.ParticleTypes.FIREWORK, far.x, far.y, far.z, 20, 3, 3, 3, 0.2);
            if (b.age % 20 == 1) {
                Fx.snd(l, b.o.x, b.o.y, b.o.z, SoundEvents.BEACON_AMBIENT, 6f, 0.5f);
                Fx.snd(l, far.x, far.y, far.z, SoundEvents.LIGHTNING_BOLT_THUNDER, 6f, 0.5f);
                distort(l, b.owner, 80);
            }
        }
    }

    // ---------- Gilded Blitz ----------
    static void tryBlitz(ServerPlayer p, St s) {
        long now = System.currentTimeMillis();
        if (now - s.lastBlitz < BLITZ_CD_MS) return;
        LivingEntity target = rayTarget(p, 64, false);
        if (target == null) return;
        s.lastBlitz = now;
        ServerLevel l = lv(p);
        for (int k = 0; k < 3; k++) {
            final int hit = k;
            later(k * 8, () -> blitzHit(p, target, l, hit));
        }
        later(24, () -> blitzFinal(p, target, l));
    }
    static void blitzHit(ServerPlayer p, LivingEntity t, ServerLevel l, int k) {
        if (!p.isAlive() || !t.isAlive()) return;
        Vec3 from = p.position(), tp = t.position();
        Vec3 dir = new Vec3(tp.x - from.x, 0, tp.z - from.z);
        dir = dir.lengthSqr() < 1e-4 ? new Vec3(1, 0, 0) : dir.normalize();
        Vec3 right = new Vec3(-dir.z, 0, dir.x);
        Vec3 dest = tp.add(right.scale(k % 2 == 0 ? 2.8 : -2.8)).add(dir.scale(-1.2));
        Fx.line(l, Fx.WHITE, from.add(0, 1, 0), dest.add(0, 1, 0), 24);
        Fx.line(l, Fx.GOLD_BIG, from.add(0, 1, 0), dest.add(0, 1, 0), 24);
        double dx = tp.x - dest.x, dz = tp.z - dest.z;
        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        p.connection.teleport(dest.x, dest.y, dest.z, yaw, 0f);
        p.addEffect(new MobEffectInstance(MobEffects.SLOW_FALLING, 80, 0, false, false));
        hurt(t, l, l.damageSources().playerAttack(p), 4f);
        t.setDeltaMovement(dir.x * 0.3, 1.0, dir.z * 0.3);
        t.hurtMarked = true;
        Fx.starBurst(l, t.getX(), t.getY() + 1, t.getZ(), 1.6);
        Fx.snd(l, t.getX(), t.getY(), t.getZ(), SoundEvents.TRIDENT_THUNDER.value(), 1.5f, 1.6f);
    }
    static void blitzFinal(ServerPlayer p, LivingEntity t, ServerLevel l) {
        if (!p.isAlive() || !t.isAlive()) return;
        Vec3 c = t.position();
        p.connection.teleport(c.x + 2, c.y, c.z, p.getYRot(), 0f);
        hurt(t, l, l.damageSources().playerAttack(p), 10f);
        Fx.supernova(l, c.x, c.y + 1, c.z, 7);
        int removed = 0, R2 = 6;
        outer:
        for (int x = -R2; x <= R2; x++) for (int y = -R2; y <= R2; y++) for (int z = -R2; z <= R2; z++) {
            if (x * x + y * y + z * z > R2 * R2) continue;
            BlockPos pos = BlockPos.containing(c.x + x, c.y + y, c.z + z);
            BlockState st = l.getBlockState(pos);
            if (st.isAir() || protectedBlock(st)) continue;
            l.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS | 16);
            if (++removed >= 1200) break outer;
        }
        for (LivingEntity e : l.getEntitiesOfClass(LivingEntity.class, new AABB(c, c).inflate(7))) {
            if (e == p || e == t) continue;
            hurt(e, l, l.damageSources().playerAttack(p), 6f);
        }
    }

    // ---------- Jacob's Ladder ----------
    static void tryLadder(ServerPlayer p, St s) {
        if (TICK - s.lastLadder < 40) return;
        LivingEntity le = rayTarget(p, 50, true);
        if (!(le instanceof ServerPlayer v)) return;
        s.lastLadder = TICK;
        ServerLevel l = lv(p);
        v.addEffect(new MobEffectInstance(MobEffects.LEVITATION, 120, 4, false, false));
        Fx.snd(l, v.getX(), v.getY(), v.getZ(), SoundEvents.BEACON_ACTIVATE, 6f, 0.5f);
        Fx.snd(l, v.getX(), v.getY(), v.getZ(), SoundEvents.END_PORTAL_SPAWN, 3f, 1.2f);
        for (ServerPlayer o : l.getServer().getPlayerList().getPlayers()) {
            if (o == p || o.level() != l || o.distanceTo(v) > 50) continue;
            for (EquipmentSlot slot : new EquipmentSlot[]{EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET}) {
                ItemStack a = o.getItemBySlot(slot);
                if (a.isEmpty() || !a.isDamageableItem()) continue;
                int max = a.getMaxDamage();
                a.setDamageValue(Math.min(max - 1, a.getDamageValue() + max / 2));
            }
        }
        for (int i = 0; i < 120; i++) {
            final int k = i;
            later(i, () -> {
                if (v.isRemoved()) return;
                Fx.pillar(l, v.getX(), v.getY(), v.getZ(), k);
                if (k % 20 == 0) Fx.snd(l, v.getX(), v.getY(), v.getZ(), SoundEvents.BEACON_AMBIENT, 4f, 0.5f);
            });
        }
        later(120, () -> { if (!v.isRemoved()) Fx.supernova(l, v.getX(), v.getY() + 1, v.getZ(), 6); });
    }
}
