package ca.saboor.lumigames;

import java.io.IOException;
import java.util.*;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LeaderboardTest {
    Store load(YamlConfiguration progress) throws IOException {
        Store store = new Store(mock(Lumigames.class));
        try (var files = mockStatic(DataFiles.class)) {
            files.when(() -> DataFiles.read(store.file("arenas.yml"))).thenReturn(new YamlConfiguration());
            files.when(() -> DataFiles.read(store.file("progress.yml"))).thenReturn(progress);
            store.load();
        }
        return store;
    }
    @Test void topTenMatchesStableSortWithOneReadPerPlayer() throws IOException {
        var progress = spy(new YamlConfiguration());
        Map<String, Long> wins = new LinkedHashMap<>();
        for (int i = 1; i <= 256; i++) {
            String id = new UUID((long) i << 32, i).toString();
            long count = (i * 17L) % 23;
            wins.put(id, count);
            progress.set(id + ".race.wins", count);
        }
        Store store = load(progress);
        List<String> expected = wins.entrySet().stream().sorted(Map.Entry.<String, Long>comparingByValue().reversed())
            .limit(10).map(e -> e.getKey().substring(0, 8) + " · " + e.getValue() + " wins").toList();
        try (var bukkit = mockStatic(Bukkit.class)) {
            OfflinePlayer unnamed = mock(OfflinePlayer.class);
            bukkit.when(() -> Bukkit.getOfflinePlayer(any(UUID.class))).thenReturn(unnamed);
            assertEquals(expected, store.leaderboard("race"));
            bukkit.verify(() -> Bukkit.getOfflinePlayer(any(UUID.class)), times(10));
            verify(progress, times(wins.size())).getLong(anyString());
        }
    }
    @Test void malformedPlayersAndOtherArenasCannotDisplaceValidResults() throws IOException {
        var progress = new YamlConfiguration();
        UUID id = UUID.randomUUID();
        progress.set("invalid.race.wins", 99);
        // UUID.fromString also accepts shortened groups and even leading plus signs.
        progress.set("1-2-3-4-5.race.wins", 101);
        progress.set("+1234567-1111-2222-3333-444444444444.race.wins", 100);
        progress.set(id + ".race.wins", 4);
        progress.set(UUID.randomUUID() + ".other.wins", 1000);
        Store store = load(progress);
        try (var bukkit = mockStatic(Bukkit.class)) {
            OfflinePlayer player = mock(OfflinePlayer.class); when(player.getName()).thenReturn("Finisher");
            bukkit.when(() -> Bukkit.getOfflinePlayer(any(UUID.class))).thenReturn(player);
            assertEquals(List.of("Finisher · 4 wins"), store.leaderboard("race"));
            assertTrue(store.leaderboard("empty").isEmpty());
        }
    }
}
