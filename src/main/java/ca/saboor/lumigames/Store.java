package ca.saboor.lumigames;

import java.io.*;
import java.util.*;
import java.util.function.Consumer;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

final class Store {
    private final Lumigames plugin;
    private ArenaIndex arenaIndex;
    final Map<String, Arena> arenas = new LinkedHashMap<>();
    private YamlConfiguration progress;
    private long revision, savedRevision;
    Store(Lumigames plugin) { this.plugin = plugin; }
    void load() throws IOException {
        arenaIndex = null;
        var yaml = DataFiles.read(file("arenas.yml"));
        for (String id : yaml.getKeys(false)) {
            try { arenas.put(id, Arena.load(id, Objects.requireNonNull(yaml.getConfigurationSection(id)))); }
            catch (RuntimeException e) { throw new IOException("Cannot load arena " + id + "; original file preserved", e); }
        }
        progress = DataFiles.read(file("progress.yml"));
    }
    File file(String name) { return new File(plugin.getDataFolder(), name); }
    List<String> setupProblems(Arena arena) {
        List<String> errors = arena.problems();
        for (Arena other : arenas.values()) {
            if (other != arena && other.enabled && arena.overlaps(other))
                errors.add("Arena bounds overlap enabled arena " + other.id + ".");
        }
        return errors;
    }
    void saveArenas() throws IOException {
        YamlConfiguration yaml = new YamlConfiguration(); arenas.forEach((id, a) -> a.save(yaml.createSection(id)));
        DataFiles.save(yaml, file("arenas.yml"));
        arenaIndex = null;
    }
    Arena arenaAt(org.bukkit.Location location) {
        if (arenaIndex == null) arenaIndex = new ArenaIndex(arenas);
        return arenaIndex.find(location);
    }
    String path(UUID player, String arena) { return player + "." + arena + "."; }
    String checkpoint(UUID player, String arena) { return progress.getString(path(player, arena) + "checkpoint"); }
    org.bukkit.Location checkpointSpawn(UUID player, String arena) { return progress.getLocation(path(player, arena) + "checkpoint-spawn"); }
    void checkpoint(UUID player, String arena, String checkpoint, long elapsed) throws IOException { checkpoint(player, arena, checkpoint, null, elapsed); }
    void checkpoint(UUID player, String arena, String checkpoint, org.bukkit.Location spawn, long elapsed) throws IOException {
        updateProgress(player, arena, data -> {
            data.set("checkpoint-spawn", checkpoint == null ? null : spawn);
            data.set("checkpoint", checkpoint);
            data.set("elapsed", elapsed);
        });
    }
    private void updateProgress(UUID player, String arena, Consumer<ConfigurationSection> edit) throws IOException {
        String key = player + "." + arena;
        ConfigurationSection data = progress.getConfigurationSection(key);
        Map<String, Object> previous = data == null ? null : data.getValues(false);
        try {
            edit.accept(data == null ? progress.createSection(key) : data);
            save();
        } catch (IOException | RuntimeException e) {
            // A later autosave must never commit a result that failed to save.
            if (previous == null) progress.set(key, null);
            else progress.createSection(key, previous);
            throw e;
        }
    }
    long elapsed(UUID player, String arena) { return progress.getLong(path(player, arena) + "elapsed"); }
    long stat(UUID player, String arena, String stat) { return progress.getLong(path(player, arena) + stat); }
    void increment(UUID player, String arena, String stat) { String p = path(player, arena) + stat; progress.set(p, progress.getLong(p) + 1); }
    void win(UUID player, String arena, long millis) throws IOException {
        updateProgress(player, arena, data -> {
            data.set("wins", data.getLong("wins") + 1);
            long best = data.getLong("best-ms");
            if (best == 0 || millis < best) data.set("best-ms", Math.max(1, millis));
            data.set("checkpoint-spawn", null);
            data.set("checkpoint", null);
            data.set("elapsed", null);
        });
    }
    List<String> leaderboard(String arena) {
        record Entry(UUID player, long wins) {}
        List<Entry> top = new ArrayList<>(10);
        String suffix = "." + arena + ".wins";
        for (String id : progress.getKeys(false)) {
            long wins = progress.getLong(id + suffix);
            if (wins <= 0 || top.size() == 10 && wins <= top.getLast().wins()) continue;
            UUID player;
            try { player = UUID.fromString(id); }
            catch (IllegalArgumentException ignored) { continue; }
            if (!player.toString().equalsIgnoreCase(id)) continue;
            if (top.size() == 10) top.removeLast();
            // Insert after equal scores to preserve the original stable ordering.
            int rank = top.size();
            while (rank > 0 && top.get(rank - 1).wins() < wins) rank--;
            top.add(rank, new Entry(player, wins));
        }
        return top.stream().map(entry -> {
            var p = org.bukkit.Bukkit.getOfflinePlayer(entry.player());
            return Objects.toString(p.getName(), entry.player().toString().substring(0, 8)) + " · " + entry.wins() + " wins";
        }).toList();
    }
    // Capture YAML and assign revisions on the server thread. Only the file write runs off-thread.
    void save() throws IOException { writeProgress(++revision, progress.saveToString()); }
    void saveAsync() {
        long version = ++revision;
        String content = progress.saveToString();
        plugin.saveProgressAsync(() -> {
            try { writeProgress(version, content); }
            catch (IOException e) { plugin.getLogger().log(java.util.logging.Level.SEVERE, "Progress save failed", e); }
        });
    }
    private synchronized void writeProgress(long version, String content) throws IOException {
        // An immediate checkpoint, win or shutdown save can overtake a queued autosave.
        if (version <= savedRevision) return;
        DataFiles.saveContent(content, file("progress.yml"));
        savedRevision = version;
    }
}
