package ca.saboor.lumigames;

import java.util.*;
import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.potion.PotionEffect;

/** Full survival state, independent of the temporary match inventory. */
record PlayerSnapshot(Location location, ItemStack[] contents, GameMode mode, double health,
    int food, float saturation, float exhaustion, int level, float exp, int totalExp,
    boolean flight, boolean flying, float flySpeed, float walkSpeed, int fire, int air,
    float fall, double absorption, Collection<PotionEffect> effects) {
    static PlayerSnapshot capture(Player p) {
        return new PlayerSnapshot(p.getLocation().clone(), cloneItems(p.getInventory().getContents()), p.getGameMode(), p.getHealth(),
            p.getFoodLevel(), p.getSaturation(), p.getExhaustion(), p.getLevel(), p.getExp(), p.getTotalExperience(),
            p.getAllowFlight(), p.isFlying(), p.getFlySpeed(), p.getWalkSpeed(), p.getFireTicks(), p.getRemainingAir(),
            p.getFallDistance(), p.getAbsorptionAmount(), List.copyOf(p.getActivePotionEffects()));
    }
    static ItemStack[] cloneItems(ItemStack[] items) {
        return Arrays.stream(items).map(i -> i == null ? null : i.clone()).toArray(ItemStack[]::new);
    }
    boolean restore(Player p) {
        p.closeInventory(); p.setGameMode(mode);
        if (p.getGameMode() != mode) return false;
        p.getInventory().setContents(cloneItems(contents));
        p.getActivePotionEffects().forEach(e -> p.removePotionEffect(e.getType())); p.addPotionEffects(effects);
        p.setHealth(Math.max(0.5, Math.min(health, Objects.requireNonNull(p.getAttribute(Attribute.MAX_HEALTH)).getValue())));
        p.setFoodLevel(food); p.setSaturation(saturation); p.setExhaustion(exhaustion);
        p.setTotalExperience(totalExp); p.setLevel(level); p.setExp(exp);
        p.setAllowFlight(flight); p.setFlying(flight && flying); p.setFlySpeed(flySpeed); p.setWalkSpeed(walkSpeed);
        p.setFireTicks(fire); p.setRemainingAir(air); p.setFallDistance(fall); p.setAbsorptionAmount(absorption);
        return true;
    }
    void save(ConfigurationSection c) {
        c.set("location", location); c.set("inventory", Arrays.asList(contents)); c.set("mode", mode.name());
        c.set("health", health); c.set("food", food); c.set("saturation", saturation); c.set("exhaustion", exhaustion);
        c.set("level", level); c.set("exp", exp); c.set("total-exp", totalExp); c.set("flight", flight); c.set("flying", flying);
        c.set("fly-speed", flySpeed); c.set("walk-speed", walkSpeed); c.set("fire", fire); c.set("air", air);
        c.set("fall", fall); c.set("absorption", absorption); c.set("effects", new ArrayList<>(effects));
    }
    static PlayerSnapshot load(ConfigurationSection c, int inventorySize) {
        List<?> values = c.getList("inventory");
        if (values == null || inventorySize <= 0 || values.size() != inventorySize) throw invalid("inventory");
        ItemStack[] items = new ItemStack[inventorySize];
        for (int i = 0; i < values.size(); i++) {
            Object value = values.get(i);
            if (value != null && !(value instanceof ItemStack)) throw invalid("inventory slot " + i);
            items[i] = (ItemStack) value;
        }
        List<?> storedEffects = c.getList("effects");
        if (storedEffects == null) throw invalid("effects");
        List<PotionEffect> effects = new ArrayList<>();
        for (Object value : storedEffects) {
            if (!(value instanceof PotionEffect effect)) throw invalid("effects");
            effects.add(effect);
        }
        Location location = c.getLocation("location");
        if (location == null) throw invalid("location");
        location.checkFinite();
        if (!c.isString("mode")) throw invalid("mode");
        return new PlayerSnapshot(location, items, GameMode.valueOf(c.getString("mode")),
            number(c, "health", 0, Double.MAX_VALUE), integer(c, "food", 0),
            (float)number(c, "saturation", 0, Float.MAX_VALUE), (float)number(c, "exhaustion", 0, Float.MAX_VALUE),
            integer(c, "level", 0), (float)number(c, "exp", 0, 1), integer(c, "total-exp", 0),
            flag(c, "flight"), flag(c, "flying"), (float)number(c, "fly-speed", -1, 1),
            (float)number(c, "walk-speed", -1, 1), integer(c, "fire", Integer.MIN_VALUE),
            integer(c, "air", Integer.MIN_VALUE), (float)number(c, "fall", -Float.MAX_VALUE, Float.MAX_VALUE),
            number(c, "absorption", 0, Double.MAX_VALUE), effects);
    }

    // Bukkit's typed getters silently substitute defaults for unreadable values.
    private static double number(ConfigurationSection c, String field, double min, double max) {
        if (!(c.get(field) instanceof Number n)) throw invalid(field);
        double value = n.doubleValue();
        if (!Double.isFinite(value) || value < min || value > max) throw invalid(field);
        return value;
    }
    private static int integer(ConfigurationSection c, String field, int min) {
        double value = number(c, field, min, Integer.MAX_VALUE);
        if (value != (int)value) throw invalid(field);
        return (int)value;
    }
    private static boolean flag(ConfigurationSection c, String field) {
        if (!(c.get(field) instanceof Boolean value)) throw invalid(field);
        return value;
    }
    private static IllegalArgumentException invalid(String field) {
        return new IllegalArgumentException("Missing or invalid recovery field: " + field);
    }
}
