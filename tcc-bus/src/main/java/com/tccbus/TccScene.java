package com.tccbus;

import com.mojang.authlib.GameProfile;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.RemotePlayer;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.Mth;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.DyedItemColor;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.phys.Vec3;

import java.util.UUID;
import java.util.function.Supplier;

/**
 * 3D-сцена: бусик ТЦК подъезжает к месту убийства, из него выходит боец,
 * хватает «жертву», ведёт к бусику, грузит и бусик уезжает.
 * Все сущности клиентские (видны только тебе), сервер ничего не знает.
 */
final class TccScene {
    static final int ID_BASE = 1_500_000_000;
    private static int idCounter = 0;

    private static final double OFFSET = 3.4;     // насколько в стороне от жертвы стоит бусик
    private static final double RUN = 24.0;       // откуда приезжает / куда уезжает
    private static final float VAN_SCALE = 4.5f;  // длина бусика в блоках

    // Тайминг (в «тиках сцены», 20 = 1 сек при скорости 100%)
    private static final float T_ARRIVE = 45, T_SOLDIER = 48, T_WALK_OUT = 58, T_GRAB = 82,
            T_DRAG = 94, T_LOAD = 122, T_LEAVE = 128, T_END = 178, T_VICTIM = 10;

    private final ClientLevel level;
    private final Supplier<Entity> victimMaker;
    private final float groundY;
    private final Vec3 victimPos, d, C, D0, S1, u;

    private Entity van, soldier, victim;
    private boolean soldierTried, victimTried, loaded;
    private float clock;

    TccScene(ClientLevel level, Vec3 victimPos, Vec3 forward, Supplier<Entity> victimMaker) {
        this.level = level;
        this.victimPos = victimPos;
        this.victimMaker = victimMaker;
        this.groundY = (float) victimPos.y;

        Vec3 f = new Vec3(forward.x, 0, forward.z);
        if (f.lengthSqr() < 1.0E-4) f = new Vec3(0, 0, 1);
        f = f.normalize();
        this.d = f.scale(-1);                       // бусик едет навстречу взгляду игрока
        Vec3 n = new Vec3(-d.z, 0, d.x);            // поперёк пути, в сторону жертвы
        this.C = new Vec3(victimPos.x, 0, victimPos.z).subtract(n.scale(OFFSET));
        this.D0 = C.add(n.scale(1.9));              // «дверь» бусика
        Vec3 toVictim = new Vec3(victimPos.x - D0.x, 0, victimPos.z - D0.z);
        this.u = toVictim.lengthSqr() < 1.0E-4 ? n : toVictim.normalize();
        this.S1 = new Vec3(victimPos.x, 0, victimPos.z).subtract(u.scale(1.0));
    }

    /** Создаёт бусик. false, если не вышло — тогда сцену не запускаем. */
    boolean start() {
        van = makeVan();
        if (van == null) return false;
        place(van, vanPos(0), vanYaw(), false);
        add(van);
        return true;
    }

    /** Один тик сцены. false — сцена закончилась. */
    boolean tick() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level != level) return false;
        TccConfig cfg = TccConfig.get();
        clock += cfg.speed / 100f;
        float t = clock;

        place(van, vanPos(t), vanYaw(), false);

        // жертва появляется чуть позже, когда оригинал уже исчез
        if (!victimTried && !loaded && t >= T_VICTIM) {
            victimTried = true;
            victim = victimMaker.get();
            if (victim != null) {
                place(victim, new Vec3(victimPos.x, groundY, victimPos.z), yawOf(D0.subtract(victimPos)), false);
                add(victim);
            }
        }

        // боец выходит из бусика
        if (!soldierTried && !loaded && t >= T_SOLDIER) {
            soldierTried = true;
            soldier = makeSoldier();
            if (soldier != null) {
                place(soldier, flat(D0), yawOf(u), false);
                add(soldier);
            }
        }

        if (soldier != null && !loaded) {
            Vec3 sp;
            float yaw;
            boolean moving = false;
            if (t < T_WALK_OUT) {
                sp = D0; yaw = yawOf(u);
            } else if (t < T_GRAB) {
                sp = D0.lerp(S1, (t - T_WALK_OUT) / (T_GRAB - T_WALK_OUT));
                yaw = yawOf(u); moving = true;
            } else if (t < T_DRAG) {
                sp = S1; yaw = yawOf(u);
            } else {
                float x = Math.min(1f, (t - T_DRAG) / (T_LOAD - T_DRAG));
                sp = S1.lerp(D0, x);
                yaw = yawOf(u.scale(-1));
                moving = x < 1f;
            }
            place(soldier, flat(sp), yaw, moving);

            if (victim != null && t >= T_DRAG) {
                Vec3 vp = sp.add(u.scale(0.9));          // жертву тащат следом
                place(victim, flat(vp), yaw, moving);
            }
        }

        // погрузка
        if (!loaded && t >= T_LOAD && (soldier != null || soldierTried)) {
            loaded = true;
            remove(soldier);
            remove(victim);
            soldier = null;
            victim = null;
            if (cfg.sound) {
                mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.IRON_DOOR_CLOSE, 0.7f));
            }
        }

        if (t >= T_END) {
            remove(van);
            remove(soldier);
            remove(victim);
            return false;
        }
        return true;
    }

    // ------------------------------------------------------------------ положения

    private Vec3 vanPos(float t) {
        if (t < T_ARRIVE) {
            float x = t / T_ARRIVE;
            float e = 1f - (1f - x) * (1f - x);
            return C.subtract(d.scale(RUN * (1f - e)));
        }
        if (t < T_LEAVE) return C;
        float s = Math.min(1f, (t - T_LEAVE) / (T_END - T_LEAVE));
        return C.add(d.scale(RUN * s * s));
    }

    private float vanYaw() {
        return yawOf(d) + (TccConfig.get().flipVan ? 180f : 0f);
    }

    private Vec3 flat(Vec3 p) {
        return new Vec3(p.x, groundY, p.z);
    }

    private static float yawOf(Vec3 v) {
        return (float) (Mth.atan2(-v.x, v.z) * 57.29577951308232);
    }

    // ------------------------------------------------------------------ сущности

    private void place(Entity e, Vec3 p, float yaw, boolean moving) {
        if (e == null) return;
        double y = (e == van) ? groundY + VAN_SCALE * 0.5 : p.y;
        e.setPos(p.x, y, p.z);
        e.setYRot(yaw);
        e.yRotO = yaw;
        e.setXRot(0);
        if (e instanceof LivingEntity le) {
            le.setYHeadRot(yaw);
            le.yHeadRotO = yaw;
            le.yBodyRot = yaw;
            le.yBodyRotO = yaw;
            if (moving) le.walkAnimation.update(0.8f, 0.4f, 1.0f);
        }
    }

    private void add(Entity e) {
        e.setId(ID_BASE + (idCounter++));
        level.addEntity(e);
    }

    private void remove(Entity e) {
        if (e != null) level.removeEntity(e.getId(), Entity.RemovalReason.DISCARDED);
    }

    private Entity makeSoldier() {
        try {
            RemotePlayer s = new RemotePlayer(level, new GameProfile(UUID.randomUUID(), "TCK"));
            s.setItemSlot(EquipmentSlot.HEAD, dyed(Items.LEATHER_HELMET, 0x4B5320));
            s.setItemSlot(EquipmentSlot.CHEST, dyed(Items.LEATHER_CHESTPLATE, 0x5C6B30));
            s.setItemSlot(EquipmentSlot.LEGS, dyed(Items.LEATHER_LEGGINGS, 0x3E4A22));
            s.setItemSlot(EquipmentSlot.FEET, dyed(Items.LEATHER_BOOTS, 0x2B2B1E));
            return s;
        } catch (Throwable ex) {
            return null;
        }
    }

    private static ItemStack dyed(Item item, int rgb) {
        ItemStack st = new ItemStack(item);
        st.set(DataComponents.DYED_COLOR, new DyedItemColor(rgb));
        return st;
    }

    /** Бусик — это клиентский item_display с нашей моделью tccbus:van. */
    private Entity makeVan() {
        try {
            Entity e = EntityType.ITEM_DISPLAY.create(level, EntitySpawnReason.LOAD);
            if (e == null) return null;

            CompoundTag item = new CompoundTag();
            item.putString("id", "minecraft:stick");
            item.putInt("count", 1);
            CompoundTag comps = new CompoundTag();
            comps.putString("minecraft:item_model", "tccbus:van");
            item.put("components", comps);

            CompoundTag tr = new CompoundTag();
            tr.put("translation", floats(0f, 0f, 0f));
            tr.put("left_rotation", floats(0f, 0f, 0f, 1f));
            tr.put("scale", floats(VAN_SCALE, VAN_SCALE, VAN_SCALE));
            tr.put("right_rotation", floats(0f, 0f, 0f, 1f));

            CompoundTag tag = new CompoundTag();
            tag.putString("id", "minecraft:item_display");
            tag.put("item", item);
            tag.putString("item_display", "none");
            tag.putString("billboard", "fixed");
            tag.put("transformation", tr);
            tag.putFloat("view_range", 3.0f);
            tag.putFloat("width", 6.0f);
            tag.putFloat("height", 6.0f);
            ListTag pos = new ListTag();
            pos.add(DoubleTag.valueOf(0)); pos.add(DoubleTag.valueOf(0)); pos.add(DoubleTag.valueOf(0));
            tag.put("Pos", pos);
            ListTag motion = new ListTag();
            motion.add(DoubleTag.valueOf(0)); motion.add(DoubleTag.valueOf(0)); motion.add(DoubleTag.valueOf(0));
            tag.put("Motion", motion);
            tag.put("Rotation", floats(0f, 0f));

            e.load(TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), tag));
            return e;
        } catch (Throwable ex) {
            return null;
        }
    }

    private static ListTag floats(float... v) {
        ListTag l = new ListTag();
        for (float x : v) l.add(FloatTag.valueOf(x));
        return l;
    }

    static Supplier<Entity> zombieMaker(ClientLevel level) {
        return () -> EntityType.ZOMBIE.create(level, EntitySpawnReason.LOAD);
    }
}
