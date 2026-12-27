package ca.saboor.lumigames;

import java.nio.file.Path;
import java.util.*;
import org.bukkit.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ArenaLookupTest {
    @TempDir Path dir;
    final World world = mock(World.class);
    Store store;
    GameListener listener;

    @BeforeEach void setup() {
        when(world.getUID()).thenReturn(UUID.randomUUID());
        when(world.getName()).thenReturn("world");
        Lumigames plugin = mock(Lumigames.class);
        when(plugin.getDataFolder()).thenReturn(dir.toFile());
        store = new Store(plugin);
        plugin.store = store;
        listener = new GameListener(plugin);
    }
    Arena add(String id, int from, int to) {
        Arena a = new Arena(id, Arena.Mode.SOLO);
        a.corner1 = new Location(world, from, 90, from);
        a.corner2 = new Location(world, to, 20, to);
        a.enabled = true;
        store.arenas.put(id, a);
        return a;
    }
    @Test void onlyNearbyArenasNeedExactBoundsChecks() {
        List<Arena> arenas = new ArrayList<>();
        for (int i = 0; i < 128; i++) {
            Arena a = spy(add("a" + i, i * 256, i * 256 + 15));
            store.arenas.put(a.id, a);
            arenas.add(a);
        }
        Location target = arenas.getLast().corner1;
        assertSame(arenas.getLast(), listener.arena(target));
        long checks = arenas.stream().flatMap(a -> mockingDetails(a).getInvocations().stream())
            .filter(call -> call.getMethod().getName().equals("inside")).count();
        assertEquals(1, checks);
    }
    @Test void matchesLinearLookupAcrossWorldsCellsAndReversedBounds() {
        World other = mock(World.class); when(other.getUID()).thenReturn(UUID.randomUUID());
        add("reverse", 129, -129);
        add("off", 180, 220).enabled = false;
        add("second", 256, 319);
        for (World w : List.of(world, other)) for (double x : new double[]{-130, -129, -128.01, -0.5, 0, 128, 129.9, 130, 200, 255.9, 256, 319.9, 320}) {
            for (double y : new double[]{19.9, 20, 90.9, 91}) {
                Location point = new Location(w, x, y, x);
                Arena expected = store.arenas.values().stream().filter(a -> a.enabled && a.inside(point)).findFirst().orElse(null);
                assertSame(expected, listener.arena(point));
            }
        }
    }
    @Test void largeRegionsKeepFirstMatchAndDoNotRequireUnboundedIndexing() {
        Arena first = add("first", -5, 5);
        Arena huge = add("huge", -30000000, 30000000);
        assertSame(first, listener.arena(first.corner1));
        assertSame(huge, listener.arena(huge.corner2));
    }
    @Test void editsAndRestoredDefinitionsUseCurrentArenaObjects() throws Exception {
        Arena original = add("test", 0, 10);
        assertSame(original, listener.arena(original.corner1));
        original.enabled = false;
        Arena restored = add("test", 0, 10);
        assertSame(restored, listener.arena(restored.corner1));
        Location old = restored.corner1;
        restored.corner1 = new Location(world, 300, 90, 300);
        restored.corner2 = new Location(world, 320, 20, 320);
        store.saveArenas();
        assertNull(listener.arena(old));
        assertSame(restored, listener.arena(restored.corner1));
        restored.enabled = false; store.saveArenas();
        assertNull(listener.arena(restored.corner1));
        restored.enabled = true; store.saveArenas();
        assertSame(restored, listener.arena(restored.corner1));
        store.arenas.remove(restored.id); store.saveArenas();
        assertNull(listener.arena(restored.corner1));
    }
}
