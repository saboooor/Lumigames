package ca.saboor.lumigames;

import java.util.*;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.*;
import org.mockito.MockedStatic;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CheckpointMenuTest {
    final Lumigames plugin = mock(Lumigames.class);
    final Player admin = mock(Player.class);
    final World world = mock(World.class);
    final Arena arena = new Arena("course", Arena.Mode.SOLO);
    final Map<String, Runnable> actions = new LinkedHashMap<>();
    String message;
    Menus menus;
    MockedStatic<Bukkit> bukkit;

    @BeforeEach void setup() {
        when(admin.hasPermission("lumigames.admin")).thenReturn(true);
        when(world.getName()).thenReturn("course_world"); when(world.getUID()).thenReturn(UUID.randomUUID());
        bukkit = mockStatic(Bukkit.class);
        bukkit.when(() -> Bukkit.getWorld(world.getUID())).thenReturn(world);
        plugin.store = new Store(plugin); plugin.store.arenas.put(arena.id, arena);
        plugin.commands = new GameCommands(plugin);
        menus = spy(new Menus(plugin));
        doAnswer(call -> {
            message = call.getArgument(2); actions.clear();
            for (Menus.Button button : call.<List<Menus.Button>>getArgument(3)) actions.put(button.label(), button.action());
            return null;
        }).when(menus).show(eq(admin), anyString(), anyString(), anyList());
    }
    @AfterEach void close() { bukkit.close(); }
    void click(String label) {
        assertTrue(actions.containsKey(label), () -> "Missing " + label + " in " + actions.keySet());
        actions.get(label).run();
    }
    @Test void browserUsesCourseOrderAndOneBasedPlateNumbersAcrossPages() {
        arena.checkpoints.put("z", new Location(world, -1.5, 66, 2));
        arena.checkpoints.put("a", new Location(world, 0, 64, 5));
        List<Location> plates = new ArrayList<>();
        for (int i = 1; i <= 11; i++) plates.add(new Location(world, i + .5, 64.1, 7.5));
        arena.checkpointPlates.put("z", plates);
        menus.edit(admin, arena); click("Browse checkpoints");
        assertEquals(List.of("1 · z", "2 · a", "Back"), List.copyOf(actions.keySet()));
        click("1 · z");
        assertTrue(message.contains("Default spawn · course_world -2 66 2"));
        assertTrue(message.contains("Plate 1 · course_world 1 64 7"));
        assertTrue(message.contains("Plate 10 · course_world 10 64 7"));
        assertFalse(message.contains("Plate 11"));
        click("Next"); assertTrue(message.contains("Plate 11 · course_world 11 64 7"));
        assertFalse(actions.containsKey("Next"));
        click("Previous"); click("Back"); click("2 · a");
        assertTrue(message.contains("Automatic plate detection"));
        arena.checkpointPlates.put("a", List.of()); click("Back"); click("2 · a");
        assertTrue(message.contains("Sign only"));
        verify(admin, never()).performCommand(anyString());
    }
    @Test void pagingRefreshesLinksAndHandlesRemovedStagesAndRevokedAccess() {
        arena.mode = Arena.Mode.RACE;
        for (int i = 1; i <= 11; i++) arena.checkpoints.put("cp" + i, new Location(world, i, 64, 1));
        menus.edit(admin, arena); click("Browse checkpoints"); click("Next");
        assertFalse(actions.containsKey("Next"));
        arena.checkpointPlates.put("cp11", List.of(new Location(world, 9, 65, 8)));
        click("11 · cp11"); assertTrue(message.contains("Plate 1 · course_world 9 65 8"));
        click("Back"); arena.checkpoints.remove("cp11"); click("11 · cp11");
        assertTrue(actions.containsKey("1 · cp1")); assertFalse(actions.containsKey("Next"));
        when(admin.hasPermission("lumigames.admin")).thenReturn(false);
        assertThrows(IllegalArgumentException.class, () -> click("1 · cp1"));
    }
    @Test void emptyCoursesHaveABackButtonAndOtherModesHideTheBrowser() {
        menus.edit(admin, arena); click("Browse checkpoints");
        assertTrue(message.contains("No checkpoints")); assertEquals(Set.of("Back"), actions.keySet());
        click("Back"); assertTrue(actions.containsKey("Browse checkpoints"));
        arena.mode = Arena.Mode.KILLS; menus.edit(admin, arena);
        assertFalse(actions.containsKey("Browse checkpoints"));
    }
    @Test void existingArenaListsKeepTenEntriesPerPageAndClampOversizedPages() {
        plugin.engine = spy(new GameEngine(plugin, plugin.store));
        doReturn(false).when(plugin.engine).pending(admin);
        when(admin.hasPermission("lumigames.play")).thenReturn(true);
        arena.enabled = true;
        for (int i = 1; i <= 10; i++) {
            Arena other = new Arena("other" + i, Arena.Mode.SOLO); other.enabled = true;
            plugin.store.arenas.put(other.id, other);
        }
        menus.home(admin, 0);
        assertEquals(10, actions.keySet().stream().filter(label -> label.endsWith("0/16")).count());
        click("Next"); assertFalse(actions.containsKey("Next")); click("Previous");
        menus.admin(admin, 99); assertTrue(actions.containsKey("other10 · Enabled"));
        assertFalse(actions.containsKey("Next")); click("Previous");
        assertEquals(10, actions.keySet().stream().filter(label -> label.endsWith("· Enabled")).count());
    }
}
