package com.goldgem;

import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.phys.Vec3;

public final class Fx {
    static final DustParticleOptions GOLD = new DustParticleOptions(0xFFC400, 1.5f);
    static final DustParticleOptions GOLD_BIG = new DustParticleOptions(0xFFD700, 3.0f);
    static final DustParticleOptions WHITE = new DustParticleOptions(0xFFFFFF, 1.3f);
    static final ParticleOptions ROD = ParticleTypes.END_ROD;

    static void p(ServerLevel l, ParticleOptions o, double x, double y, double z, int n, double dx, double dy, double dz, double sp) {
        l.sendParticles(o, x, y, z, n, dx, dy, dz, sp);
    }
    static void snd(ServerLevel l, double x, double y, double z, SoundEvent s, float v, float pitch) {
        l.playSound(null, x, y, z, s, SoundSource.PLAYERS, v, pitch);
    }
    static void line(ServerLevel l, ParticleOptions o, Vec3 a, Vec3 b, int steps) {
        for (int i = 0; i <= steps; i++) {
            double t = i / (double) steps;
            p(l, o, a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t, a.z + (b.z - a.z) * t, 1, 0.02, 0.02, 0.02, 0);
        }
    }
    static void ring(ServerLevel l, ParticleOptions o, double cx, double cy, double cz, double r, int n, double rot, double up) {
        for (int i = 0; i < n; i++) {
            double a = rot + i * 2 * Math.PI / n;
            if (up == 0) p(l, o, cx + Math.cos(a) * r, cy, cz + Math.sin(a) * r, 1, 0, 0, 0, 0);
            else p(l, o, cx + Math.cos(a) * r, cy, cz + Math.sin(a) * r, 0, 0, up, 0, 1);
        }
    }

    /** Signature look: a golden armillary sphere (three tilted, counter-rotating rings), a halo, a rotating hexagram sigil on the ground. */
    static void aura(ServerLevel l, ServerPlayer pl, long t) {
        double cx = pl.getX(), cy = pl.getY() + 1.0, cz = pl.getZ();
        if (t % 2 == 0) {
            double[][] tilt = {{0.0, 0.0}, {1.1, 0.4}, {-1.1, 0.4}};
            for (int r = 0; r < 3; r++) {
                double rad = 1.5 + 0.25 * r;
                double spin = t * (0.05 + 0.03 * r) * (r == 1 ? -1 : 1);
                double ax = tilt[r][0] + t * 0.01 * (r == 2 ? -1 : 1), az = tilt[r][1];
                for (int i = 0; i < 10; i++) {
                    double a = spin + i * Math.PI / 5;
                    double x = Math.cos(a) * rad, y = 0, z = Math.sin(a) * rad;
                    double y1 = y * Math.cos(ax) - z * Math.sin(ax), z1 = y * Math.sin(ax) + z * Math.cos(ax);
                    double x2 = x * Math.cos(az) - y1 * Math.sin(az), y2 = x * Math.sin(az) + y1 * Math.cos(az);
                    p(l, r == 1 ? ROD : GOLD, cx + x2, cy + y2, cz + z1, 1, 0, 0, 0, 0);
                }
            }
            p(l, ROD, cx, cy + 1.7, cz, 1, 0.05, 0.05, 0.05, 0.0);
            ring(l, GOLD, cx, cy + 1.0, cz, 0.5, 8, t * 0.15, 0);
        }
        if (t % 3 == 0) p(l, ParticleTypes.ENCHANT, cx, cy + 0.6, cz, 4, 1.0, 1.0, 1.0, 0.3);
        if (t % 6 == 0) {
            double fy = pl.getY() + 0.08, R = 3.2, rot = t * 0.02;
            ring(l, GOLD, cx, fy, cz, R, 24, rot, 0);
            for (int k = 0; k < 6; k++) {
                double a1 = rot + k * Math.PI / 3, a2 = rot + (k + 2) * Math.PI / 3;
                Vec3 v1 = new Vec3(cx + Math.cos(a1) * R, fy, cz + Math.sin(a1) * R);
                Vec3 v2 = new Vec3(cx + Math.cos(a2) * R, fy, cz + Math.sin(a2) * R);
                line(l, WHITE, v1, v2, 6);
            }
        }
        if (t % 120 == 0) {
            snd(l, cx, cy, cz, SoundEvents.BELL_RESONATE, 0.8f, 0.5f);
            snd(l, cx, cy, cz, SoundEvents.BEACON_AMBIENT, 0.6f, 0.5f);
            for (int i = 0; i <= 12; i++) {
                final int r = i;
                GoldGemMod.later(i, () -> ring(l, ROD, cx, pl.getY() + 0.1, cz, 1 + r, 40, 0, 0.03));
            }
        }
    }

    static void activate(ServerLevel l, ServerPlayer pl) {
        double x = pl.getX(), y = pl.getY(), z = pl.getZ();
        snd(l, x, y, z, SoundEvents.BEACON_ACTIVATE, 1.2f, 0.6f);
        snd(l, x, y, z, SoundEvents.BELL_RESONATE, 1.5f, 0.4f);
        for (int i = 0; i <= 16; i++) {
            final int r = i;
            GoldGemMod.later(i, () -> {
                ring(l, GOLD_BIG, x, y + 0.1, z, r * 0.6, 48, 0, 0);
                ring(l, ROD, x, y + 0.1, z, r * 0.6, 48, 0.1, 0.1);
            });
        }
        for (int i = 0; i < 30; i++) GoldGemMod.later(i, () -> p(l, ROD, x, y + 0.5, z, 0, 0, 1.2, 0, 0.6));
    }

    static void deactivate(ServerLevel l, ServerPlayer pl) {
        double x = pl.getX(), y = pl.getY(), z = pl.getZ();
        snd(l, x, y, z, SoundEvents.BEACON_DEACTIVATE, 1.2f, 0.6f);
        for (int i = 0; i <= 10; i++) {
            final int r = 10 - i;
            GoldGemMod.later(i, () -> ring(l, WHITE, x, y + 1, z, r * 0.5, 36, 0, 0));
        }
        p(l, ParticleTypes.FIREWORK, x, y + 1, z, 30, 0.3, 0.6, 0.3, 0.05);
    }

    /** Small star exploding: rays in three planes, bright core. */
    static void starBurst(ServerLevel l, double x, double y, double z, double scale) {
        for (int plane = 0; plane < 3; plane++) {
            for (int k = 0; k < 8; k++) {
                double a = k * Math.PI / 4;
                for (int s = 1; s <= 5; s++) {
                    double d = s * 0.2 * scale, c = Math.cos(a) * d, sn = Math.sin(a) * d;
                    double px = x, py = y, pz = z;
                    if (plane == 0) { px += c; pz += sn; }
                    else if (plane == 1) { px += c; py += sn; }
                    else { pz += c; py += sn; }
                    p(l, s % 2 == 0 ? ROD : GOLD, px, py, pz, 1, 0, 0, 0, 0);
                }
            }
        }
        p(l, ParticleTypes.FIREWORK, x, y, z, 14, 0.1, 0.1, 0.1, 0.12);
        snd(l, x, y, z, SoundEvents.AMETHYST_BLOCK_RESONATE, 1.5f, 1.8f);
    }

    static void supernova(ServerLevel l, double x, double y, double z, double maxR) {
        snd(l, x, y, z, SoundEvents.WARDEN_SONIC_BOOM, 2f, 0.7f);
        snd(l, x, y, z, SoundEvents.BEACON_ACTIVATE, 2f, 0.5f);
        snd(l, x, y, z, SoundEvents.LIGHTNING_BOLT_THUNDER, 3f, 0.5f);
        p(l, ParticleTypes.SONIC_BOOM, x, y, z, 1, 0, 0, 0, 0);
        starBurst(l, x, y, z, maxR / 2);
        for (int i = 1; i <= 10; i++) {
            final double r = maxR * i / 10.0;
            GoldGemMod.later(i, () -> {
                for (int k = 0; k < 90; k++) {
                    double th = Math.acos(2 * GoldGemMod.R.nextDouble() - 1), ph = 2 * Math.PI * GoldGemMod.R.nextDouble();
                    p(l, k % 3 == 0 ? ROD : (k % 3 == 1 ? GOLD_BIG : WHITE), x + r * Math.sin(th) * Math.cos(ph), y + r * Math.cos(th), z + r * Math.sin(th) * Math.sin(ph), 1, 0, 0, 0, 0);
                }
                ring(l, ROD, x, y, z, r, 60, 0, 0);
            });
        }
    }

    static void pillar(ServerLevel l, double x, double y, double z, long t) {
        for (double h = -10; h <= 70; h += 1.0) {
            p(l, ROD, x, y + h, z, 1, 0.15, 0, 0.15, 0);
            if (((int) h) % 2 == 0) p(l, WHITE, x, y + h, z, 1, 0.5, 0, 0.5, 0);
            double a = t * 0.4 + h * 0.5;
            p(l, GOLD, x + Math.cos(a) * 2.2, y + h, z + Math.sin(a) * 2.2, 1, 0, 0, 0, 0);
            p(l, GOLD, x + Math.cos(a + Math.PI) * 2.2, y + h, z + Math.sin(a + Math.PI) * 2.2, 1, 0, 0, 0, 0);
        }
        if (t % 8 == 0) for (int k = 0; k < 4; k++) ring(l, ROD, x, y + ((t * 2 + k * 20) % 80) - 10, z, 5, 24, 0, 0);
    }
}
