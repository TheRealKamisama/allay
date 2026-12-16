package dev.allay.gametest;

import dev.allay.server.ServerPlayerActor;
import dev.allay.server.ServerRuntime;
import dev.allay.server.bot.BotManager;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobSpawnType;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** A walled square to fight in, for combat tests and the combat bench. Feet stand at relative y=2. */
final class Arena {
    final GameTestHelper helper;
    final ServerLevel level;
    final int size;

    Arena(GameTestHelper helper, int size) {
        this.helper = helper;
        this.level = helper.getLevel();
        this.size = size;
        // Undead burn by day, and spiders are peaceful.
        level.setDayTime(18000);
        level.getServer().setPvpAllowed(true);
        // Craters in the floor would swallow the last mobs of a fight.
        level.getGameRules().getRule(net.minecraft.world.level.GameRules.RULE_MOBGRIEFING).set(false, level.getServer());
        for (int i = 0; i < size; i++) {
            for (int y = 2; y <= 5; y++) {
                helper.setBlock(i, y, 0, Blocks.GLASS);
                helper.setBlock(i, y, size - 1, Blocks.GLASS);
                helper.setBlock(0, y, i, Blocks.GLASS);
                helper.setBlock(size - 1, y, i, Blocks.GLASS);
            }
        }
    }

    Vec3 at(double x, double z) {
        return helper.absoluteVec(new Vec3(x, 2, z));
    }

    ServerPlayerActor bot(String name, double x, double z) {
        ServerPlayer old = level.getServer().getPlayerList().getPlayerByName(name);
        if (old != null) remove(name);
        ServerPlayerActor a = BotManager.spawn(ServerRuntime.get(), name, level, at(x, z), GameType.SURVIVAL);
        Player p = a.player();
        p.getInventory().clearContent();
        p.removeAllEffects();
        p.setHealth(p.getMaxHealth());
        p.getFoodData().setFoodLevel(20);
        p.getFoodData().setSaturation(5);
        return a;
    }

    void remove(String name) {
        for (ServerPlayerActor a : BotManager.bots(ServerRuntime.get())) if (a.name().equals(name)) BotManager.despawn(ServerRuntime.get(), a);
    }

    <T extends Mob> T mob(EntityType<T> type, double x, double z) {
        T m = type.create(level);
        Vec3 p = at(x, z);
        m.moveTo(p.x, p.y, p.z, 0, 0);
        m.finalizeSpawn(level, level.getCurrentDifficultyAt(BlockPos.containing(p)), MobSpawnType.MOB_SUMMONED, null);
        // Random spawn gear and babies would make rounds incomparable.
        if (m instanceof net.minecraft.world.entity.monster.Zombie z1) z1.setBaby(false);
        for (EquipmentSlot s : EquipmentSlot.values()) if (s.isArmor()) m.setItemSlot(s, ItemStack.EMPTY);
        if (m.getVehicle() != null) m.stopRiding();
        for (Entity r : List.copyOf(m.getPassengers())) r.discard();
        m.setPersistenceRequired();
        level.addFreshEntity(m);
        return m;
    }

    /** Puts {@code n} mobs on a ring around the centre of the arena. */
    <T extends Mob> List<T> ring(EntityType<T> type, int n, double radius, double turn) {
        List<T> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            double a = turn + 2 * Math.PI * i / n;
            out.add(mob(type, size / 2.0 + radius * Math.cos(a), size / 2.0 + radius * Math.sin(a)));
        }
        return out;
    }

    void clear() {
        BlockPos o = helper.absolutePos(BlockPos.ZERO);
        for (Entity e : level.getEntities((Entity) null, new AABB(o.getX() - 4, o.getY() - 8, o.getZ() - 4, o.getX() + size + 4, o.getY() + 24, o.getZ() + size + 4),
                e -> !(e instanceof Player))) e.discard();
    }

    static void give(Player p, Object... itemsAndCounts) {
        for (int i = 0; i < itemsAndCounts.length; i += 2) {
            p.getInventory().add(new ItemStack((Item) itemsAndCounts[i], (Integer) itemsAndCounts[i + 1]));
        }
    }

    static void wear(Player p, Item head, Item chest, Item legs, Item feet) {
        p.setItemSlot(EquipmentSlot.HEAD, new ItemStack(head));
        p.setItemSlot(EquipmentSlot.CHEST, new ItemStack(chest));
        p.setItemSlot(EquipmentSlot.LEGS, new ItemStack(legs));
        p.setItemSlot(EquipmentSlot.FEET, new ItemStack(feet));
    }

    static void iron(Player p) {
        wear(p, Items.IRON_HELMET, Items.IRON_CHESTPLATE, Items.IRON_LEGGINGS, Items.IRON_BOOTS);
    }

    static void diamond(Player p) {
        wear(p, Items.DIAMOND_HELMET, Items.DIAMOND_CHESTPLATE, Items.DIAMOND_LEGGINGS, Items.DIAMOND_BOOTS);
    }
}
