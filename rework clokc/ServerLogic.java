package com.chronorewind;

import java.util.*;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.AbstractArrow;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.vehicle.AbstractMinecart;
import net.minecraft.world.entity.vehicle.Boat;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.event.entity.ProjectileImpactEvent;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.EntityJoinLevelEvent;
import net.minecraftforge.event.entity.living.LivingAttackEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.network.PacketDistributor;

public class ServerLogic {
    static final int HISTORY = 100;          // 5 วินาที
    static final double RADIUS = 3.0;
    static final double RECORD_RANGE = 64.0;
    static final String PROJ_TAG = "chrono_projectile";
    static final boolean RESTORE_HEALTH = true;
    static final String TAG = "chrono_prev_noai";
    static final Set<UUID> ACTIVE = new HashSet<>();

    record Snap(Vec3 pos, Vec3 motion, float yRot, float xRot, float head, float body, float health, float fall) {}

    static class Track {
        final ArrayDeque<Snap> history = new ArrayDeque<>();
        boolean rewinding;
        int age;
    }

    private final Map<Mob, Track> tracks = new HashMap<>();

    static class Shot {
        final ArrayDeque<Vec3> path = new ArrayDeque<>();
        boolean rewinding;
        int age;
    }

    private final Map<Entity, Shot> shots = new HashMap<>();

    // ลูกธนู/ลูกไฟ และเอนทิตีพลังที่กำลังพุ่งจากมอดอื่น
    static boolean isShot(Entity e) {
        if (e instanceof Projectile p) return !(p.getOwner() instanceof Player);
        if (e instanceof LivingEntity || e instanceof Boat || e instanceof AbstractMinecart) return false;
        var key = ForgeRegistries.ENTITY_TYPES.getKey(e.getType());
        return key != null && !key.getNamespace().equals("minecraft")
                && e.getDeltaMovement().lengthSqr() > 0.04;
    }

    static boolean hostile(Mob m) {
        return m instanceof Enemy || m.getType().getCategory() == MobCategory.MONSTER;
    }

    @SubscribeEvent
    public void onTick(TickEvent.LevelTickEvent e) {
        if (e.phase != TickEvent.Phase.END || !(e.level instanceof ServerLevel level)) return;

        tickShots(level);

        Set<Mob> near = new HashSet<>();
        for (ServerPlayer p : level.players()) {
            near.addAll(level.getEntitiesOfClass(Mob.class, p.getBoundingBox().inflate(RECORD_RANGE),
                    m -> m.isAlive() && hostile(m)));
        }
        for (Mob m : near) tracks.computeIfAbsent(m, k -> new Track());

        Iterator<Map.Entry<Mob, Track>> it = tracks.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Mob, Track> entry = it.next();
            Mob m = entry.getKey();
            Track t = entry.getValue();
            if (m.level() != level) continue;
            if (!m.isAlive() || m.isRemoved() || (!t.rewinding && !near.contains(m))) {
                if (t.rewinding) stop(m, t);
                it.remove();
                continue;
            }
            if (!t.rewinding && !t.history.isEmpty() && inAura(level, m)) start(m, t);
            if (t.rewinding) {
                step(level, m, t);
            } else {
                t.history.addLast(new Snap(m.position(), m.getDeltaMovement(), m.getYRot(), m.getXRot(),
                        m.getYHeadRot(), m.yBodyRot, m.getHealth(), m.fallDistance));
                if (t.history.size() > HISTORY) t.history.removeFirst();
            }
        }
    }

    private boolean inAura(ServerLevel level, Mob m) {
        for (ServerPlayer p : level.players()) {
            if (ACTIVE.contains(p.getUUID()) && p.isAlive() && !p.isSpectator()
                    && distSqr(m.getBoundingBox(), p.getBoundingBox().getCenter()) <= RADIUS * RADIUS) return true;
        }
        return false;
    }

    private static double distSqr(AABB b, Vec3 v) {
        double dx = v.x - Mth.clamp(v.x, b.minX, b.maxX);
        double dy = v.y - Mth.clamp(v.y, b.minY, b.maxY);
        double dz = v.z - Mth.clamp(v.z, b.minZ, b.maxZ);
        return dx * dx + dy * dy + dz * dz;
    }

    private void tickShots(ServerLevel level) {
        for (ServerPlayer p : level.players()) {
            for (Entity e : level.getEntitiesOfClass(Entity.class, p.getBoundingBox().inflate(RECORD_RANGE),
                    ServerLogic::isShot)) {
                shots.computeIfAbsent(e, k -> new Shot());
            }
        }
        for (Map.Entry<Entity, Shot> entry : new ArrayList<>(shots.entrySet())) {
            Entity e = entry.getKey();
            Shot s = entry.getValue();
            if (e.level() != level) continue;
            if (e.isRemoved()) { shots.remove(e); continue; }
            if (!s.rewinding) {
                s.path.addLast(e.position());
                if (s.path.size() > HISTORY) s.path.removeFirst();
                if (threatens(level, e)) rewindShot(e);
            }
            if (s.rewinding) {
                Vec3 v = s.path.pollLast();
                if (v == null) {
                    // ย้อนถึงจุดปล่อยแล้ว หายกลับเข้าอาวุธ
                    e.discard();
                    shots.remove(e);
                    continue;
                }
                e.setPos(v.x, v.y, v.z);
                e.setDeltaMovement(Vec3.ZERO);
                e.hasImpulse = true;
                e.hurtMarked = true;
                if (s.age++ % 4 == 0) {
                    level.playSound(null, v.x, v.y, v.z, ChronoMod.TICK.get(), SoundSource.HOSTILE, 0.6f, 1.4f);
                }
            }
        }
    }

    // เช็กทั้งเส้นทางของ tick ถัดไป เพราะลูกธนูเร็วอาจข้ามระยะ 3 บล็อก
    private boolean threatens(ServerLevel level, Entity e) {
        Vec3 motion = e.getDeltaMovement();
        if (motion.lengthSqr() < 0.01) return false;
        for (ServerPlayer p : level.players()) {
            if (!ACTIVE.contains(p.getUUID()) || !p.isAlive() || p.isSpectator()) continue;
            Vec3 c = p.getBoundingBox().getCenter();
            double f = Mth.clamp(c.subtract(e.position()).dot(motion) / motion.lengthSqr(), 0.0, 1.0);
            if (e.position().add(motion.scale(f)).distanceToSqr(c) <= RADIUS * RADIUS) return true;
        }
        return false;
    }

    private void rewindShot(Entity e) {
        Shot s = shots.computeIfAbsent(e, k -> new Shot());
        if (s.rewinding) return;
        s.rewinding = true;
        e.setNoGravity(true);
        if (e instanceof AbstractArrow a) a.setNoPhysics(true);
        e.getPersistentData().putBoolean(PROJ_TAG, true);
        Net.CH.send(PacketDistributor.TRACKING_ENTITY.with(() -> e), new Net.Rewinding(e.getId(), true));
        if (e instanceof Projectile p && p.getOwner() instanceof Mob m) rewindMob(m);
    }

    private void rewindMob(Mob m) {
        if (!hostile(m) || !m.isAlive()) return;
        Track t = tracks.computeIfAbsent(m, k -> new Track());
        if (!t.rewinding && !t.history.isEmpty()) start(m, t);
    }

    private void start(Mob m, Track t) {
        t.rewinding = true;
        t.age = 0;
        m.getPersistentData().putBoolean(TAG, m.isNoAi());
        m.setNoAi(true);
        m.getNavigation().stop();
        m.stopRiding();
        Net.CH.send(PacketDistributor.TRACKING_ENTITY.with(() -> m), new Net.Rewinding(m.getId(), true));
    }

    private void step(ServerLevel level, Mob m, Track t) {
        Snap s = t.history.pollLast();
        if (s == null) { stop(m, t); return; }
        m.moveTo(s.pos().x, s.pos().y, s.pos().z, s.yRot(), s.xRot());
        m.setYHeadRot(s.head());
        m.setYBodyRot(s.body());
        m.setDeltaMovement(s.motion());
        m.fallDistance = s.fall();
        if (RESTORE_HEALTH) m.setHealth(s.health());
        if (m instanceof Creeper c) c.setSwellDir(-1);
        if (t.age++ % 4 == 0) {
            level.playSound(null, m.getX(), m.getY(), m.getZ(), ChronoMod.TICK.get(), SoundSource.HOSTILE, 0.6f, 1.0f);
        }
        if (t.history.isEmpty()) stop(m, t);
    }

    private static void restore(Mob m) {
        if (!m.getPersistentData().contains(TAG)) return;
        m.setNoAi(m.getPersistentData().getBoolean(TAG));
        m.getPersistentData().remove(TAG);
    }

    private void stop(Mob m, Track t) {
        t.rewinding = false;
        restore(m);
        m.setTarget(null);
        Net.CH.send(PacketDistributor.TRACKING_ENTITY.with(() -> m), new Net.Rewinding(m.getId(), false));
    }

    @SubscribeEvent
    public void onAttack(LivingAttackEvent e) {
        if (e.getEntity().level().isClientSide) return;
        Entity source = e.getSource().getEntity();
        Entity direct = e.getSource().getDirectEntity();
        if (source instanceof Mob m) {
            Track t = tracks.get(m);
            if (t != null && t.rewinding) { e.setCanceled(true); return; }
        }
        if (!(e.getEntity() instanceof ServerPlayer p) || !ACTIVE.contains(p.getUUID())) return;
        boolean ranged = direct != null && direct != source;
        boolean fromMob = source instanceof Mob m && hostile(m);
        if (!ranged && !fromMob) return;
        e.setCanceled(true);                       // ดาเมจเป็นศูนย์
        if (source instanceof Mob m) rewindMob(m);
        if (direct != null && direct != source && isShot(direct)) rewindShot(direct);
    }

    @SubscribeEvent
    public void onImpact(ProjectileImpactEvent e) {
        Projectile pr = e.getProjectile();
        if (pr.level().isClientSide) return;
        Shot s = shots.get(pr);
        boolean hitsUser = e.getRayTraceResult() instanceof net.minecraft.world.phys.EntityHitResult hit
                && hit.getEntity() instanceof Player p && ACTIVE.contains(p.getUUID()) && isShot(pr);
        if (hitsUser) rewindShot(pr);
        if (hitsUser || (s != null && s.rewinding)) e.setCanceled(true);
    }

    // กันม็อบค้าง NoAI ถ้าเซฟ/ปิดเกมระหว่างย้อนเวลา
    @SubscribeEvent
    public void onJoin(EntityJoinLevelEvent e) {
        if (e.getLevel().isClientSide) return;
        Entity en = e.getEntity();
        if (en instanceof Mob m) restore(m);
        if (e.loadedFromDisk() && en.getPersistentData().getBoolean(PROJ_TAG)) e.setCanceled(true);
        else if (en instanceof Projectile && isShot(en)) {
            shots.computeIfAbsent(en, k -> new Shot()).path.addLast(en.position());
        }
    }

    @SubscribeEvent
    public void onStop(ServerStoppingEvent e) {
        tracks.keySet().forEach(ServerLogic::restore);
        tracks.clear();
        shots.clear();
        ACTIVE.clear();
    }

    @SubscribeEvent
    public void onLogin(PlayerEvent.PlayerLoggedInEvent e) {
        if (e.getEntity() instanceof ServerPlayer p) {
            for (UUID id : ACTIVE) Net.CH.send(PacketDistributor.PLAYER.with(() -> p), new Net.Aura(id, true));
        }
    }

    @SubscribeEvent
    public void onLogout(PlayerEvent.PlayerLoggedOutEvent e) {
        UUID id = e.getEntity().getUUID();
        if (ACTIVE.remove(id)) Net.CH.send(PacketDistributor.ALL.noArg(), new Net.Aura(id, false));
    }
}
