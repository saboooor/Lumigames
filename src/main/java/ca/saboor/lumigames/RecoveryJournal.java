package ca.saboor.lumigames;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.UUID;
import org.bukkit.Location;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

/** Cache the validated snapshot only while the saved contents still match. */
record RecoveryJournal(String source, String arena, String session, PlayerSnapshot snapshot, Location destination) {
    static RecoveryJournal write(File file, Session game) throws IOException {
        var yaml = new YamlConfiguration();
        yaml.set("player", game.player.toString());
        yaml.set("arena", game.arena.id);
        yaml.set("session", game.sessionId);
        yaml.set("return", game.returnLocation);
        game.snapshot.save(yaml.createSection("snapshot"));
        String source = yaml.saveToString();
        DataFiles.createContent(source, file);
        return new RecoveryJournal(source, game.arena.id, game.sessionId, game.snapshot, game.returnLocation);
    }

    static RecoveryJournal read(File file, RecoveryJournal cached, UUID player, int inventorySize) throws IOException {
        String source = Files.readString(file.toPath());
        if (cached != null && cached.snapshot.contents().length == inventorySize && source.equals(cached.source)) return cached;
        var yaml = new YamlConfiguration();
        try {
            yaml.loadFromString(source);
        } catch (InvalidConfigurationException e) {
            throw new IOException("Invalid recovery data in " + file, e);
        }
        // Legacy files used only the filename to identify the player.
        if (yaml.isSet("player") && !player.toString().equalsIgnoreCase(yaml.getString("player")))
            throw new IOException("Recovery file belongs to a different player: " + file);
        var section = yaml.getConfigurationSection("snapshot");
        if (section == null) throw new IOException("Missing recovery snapshot in " + file);
        PlayerSnapshot snapshot = PlayerSnapshot.load(section, inventorySize);
        Location destination = yaml.isSet("return") ? yaml.getLocation("return") : snapshot.location();
        if (destination == null) throw new IOException("Invalid return location in " + file);
        destination.checkFinite();
        return new RecoveryJournal(source, yaml.getString("arena"), yaml.getString("session"), snapshot, destination);
    }

    boolean matches(File file) throws IOException {
        return source.equals(Files.readString(file.toPath()));
    }
}
