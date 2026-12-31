package ca.saboor.lumigames;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/** Cache the validated snapshot only while the saved contents still match. */
record RecoveryJournal(String source, String arena, String session, PlayerSnapshot snapshot, ReturnPoint point) implements RecoveryFile {
    // Location holds a weak world reference and teleport listeners can mutate it.
    // Keep the saved coordinates independent and resolve the live world on every retry.
    private record ReturnPoint(UUID world, double x, double y, double z, float yaw, float pitch) {
        static ReturnPoint capture(Location location) throws IOException {
            if (location == null || !location.isWorldLoaded()) throw new IOException("Invalid or unavailable return location");
            location.checkFinite();
            return new ReturnPoint(location.getWorld().getUID(), location.getX(), location.getY(), location.getZ(),
                location.getYaw(), location.getPitch());
        }
    }
    @Override public Location destination() {
        World world = Bukkit.getWorld(point.world());
        return world == null ? null : new Location(world, point.x(), point.y(), point.z(), point.yaw(), point.pitch());
    }

    static RecoveryJournal write(File file, Session game) throws IOException {
        ReturnPoint point = ReturnPoint.capture(game.returnLocation);
        var yaml = new YamlConfiguration();
        yaml.set("player", game.player.toString());
        yaml.set("arena", game.arena.id);
        yaml.set("session", game.sessionId);
        yaml.set("return", game.returnLocation);
        game.snapshot.save(yaml.createSection("snapshot"));
        String source = yaml.saveToString();
        DataFiles.createContent(source, file);
        return new RecoveryJournal(source, game.arena.id, game.sessionId, game.snapshot, point);
    }

    static RecoveryFile read(File file, RecoveryFile cached, UUID player, int inventorySize) throws IOException {
        String source = Files.readString(file.toPath());
        if (cached != null && source.equals(cached.source())) {
            if (cached instanceof RecoveryJournal saved && saved.snapshot.contents().length == inventorySize) return saved;
            if (cached instanceof WaitingForWorld waiting && Bukkit.getWorld(waiting.world()) == null) return waiting;
        }
        // Bukkit can silently drop a Location when its world is absent. In particular,
        // a lost fixed exit would look like a legacy file that should use the entry point.
        var options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setCodePointLimit(source.length());
        Object raw = new Yaml(new SafeConstructor(options)).load(source);
        if (!(raw instanceof Map<?, ?> root) || !(root.get("snapshot") instanceof Map<?, ?> original))
            throw new IOException("Missing recovery snapshot in " + file);
        // Legacy files used only the filename to identify the player.
        if (root.containsKey("player") && !player.toString().equalsIgnoreCase(String.valueOf(root.get("player"))))
            throw new IOException("Recovery file belongs to a different player: " + file);
        String entryWorld = locationWorld(original.get("location"));
        String exitWorld = root.containsKey("return") ? locationWorld(root.get("return")) : entryWorld;
        if (Bukkit.getWorld(entryWorld) == null) return new WaitingForWorld(source, entryWorld);
        if (Bukkit.getWorld(exitWorld) == null) return new WaitingForWorld(source, exitWorld);
        var yaml = new YamlConfiguration();
        try {
            yaml.loadFromString(source);
        } catch (InvalidConfigurationException e) {
            throw new IOException("Invalid recovery data in " + file, e);
        }
        var section = yaml.getConfigurationSection("snapshot");
        if (section == null) throw new IOException("Missing recovery snapshot in " + file);
        PlayerSnapshot snapshot = PlayerSnapshot.load(section, inventorySize);
        // A failed ItemStack deserializer can return null, just like a genuinely empty slot.
        if (!(original.get("inventory") instanceof List<?> slots) || slots.size() != inventorySize)
            throw new IOException("Invalid recovery inventory in " + file);
        for (int i = 0; i < slots.size(); i++) {
            if (slots.get(i) != null && snapshot.contents()[i] == null)
                throw new IOException("Unreadable recovery inventory slot " + i + " in " + file);
        }
        Location destination = root.containsKey("return") ? yaml.getLocation("return") : snapshot.location();
        return new RecoveryJournal(source, yaml.getString("arena"), yaml.getString("session"), snapshot, ReturnPoint.capture(destination));
    }

    private static String locationWorld(Object value) throws IOException {
        if (!(value instanceof Map<?, ?> location) || !(location.get("world") instanceof String name) || name.isBlank())
            throw new IOException("Missing world in recovery location");
        // Bukkit also converts missing or unreadable coordinates to zero.
        for (String field : List.of("x", "y", "z", "yaw", "pitch")) {
            if (!location.containsKey(field) && (field.equals("yaw") || field.equals("pitch"))) continue;
            if (!(location.get(field) instanceof Number n) || !Double.isFinite(n.doubleValue()))
                throw new IOException("Invalid recovery location field: " + field);
        }
        return name;
    }

    boolean matches(File file) throws IOException {
        return source.equals(Files.readString(file.toPath()));
    }
}
