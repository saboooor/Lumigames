package ca.saboor.lumigames;

import java.io.File;
import java.nio.file.Files;
import org.bukkit.*;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockbukkit.mockbukkit.*;
import static org.junit.jupiter.api.Assertions.*;

class EntryRecoveryTest {
    private ServerMock server;
    private Plugin plugin;
    private PluginLifecycleTest.TestPlayer player;
    private Location original;
    private File journal;

    @BeforeEach void setup() throws Exception {
        server = MockBukkit.mock();
        World world = server.addSimpleWorld("world");
        plugin = MockBukkit.loadJar(System.getProperty("lumigames.jar"));
        var yaml = new YamlConfiguration();
        yaml.set("course.mode", "SOLO");
        yaml.set("course.enabled", true);
        yaml.set("course.corner1", new Location(world, 0, 0, 0));
        yaml.set("course.corner2", new Location(world, 20, 100, 20));
        yaml.set("course.start", new Location(world, 5, 65, 5));
        yaml.set("course.checkpoints.one", new Location(world, 8, 65, 8));
        yaml.save(new File(plugin.getDataFolder(), "arenas.yml"));
        server.getPluginManager().enablePlugin(plugin);
        player = new PluginLifecycleTest.TestPlayer(server);
        server.addPlayer(player);
        player.addAttachment(plugin, "lumigames.play", true);
        player.addAttachment(plugin, "lumigames.admin", true);
        server.getScheduler().performOneTick();
        original = new Location(world, 45, 70, 40, 60, 15);
        assertTrue(player.teleport(original));
        player.setLevel(13);
        player.setFireTicks(36);
        player.setFallDistance(4);
        player.getInventory().setItem(5, ItemStack.of(Material.EMERALD, 2));
        journal = new File(plugin.getDataFolder(), "recovery/" + player.getUniqueId() + ".yml");
    }

    @AfterEach void stop() { MockBukkit.unmock(); }

    @Test void cancellingTheRequiredModeCannotLeaveACreativePlayerInTheCourse() {
        player.setGameMode(GameMode.CREATIVE);
        server.getPluginManager().registerEvents(new Listener() {
            @EventHandler public void cancelAdventure(PlayerGameModeChangeEvent event) {
                if (event.getNewGameMode() == GameMode.ADVENTURE) event.setCancelled(true);
            }
        }, plugin);
        assertTrue(player.performCommand("lg join course"));
        assertEquals(GameMode.CREATIVE, player.getGameMode());
        assertRestored();
    }

    @Test void aMissingFixedExitWaitsForItsWorldAndRetainsRealInventoryData() throws Exception {
        assertTrue(player.performCommand("lg join course"));
        String saved = Files.readString(journal.toPath());
        String adjusted = saved.replaceFirst("world: world", "world: return_world");
        assertNotEquals(saved, adjusted);
        Files.writeString(journal.toPath(), adjusted);
        assertTrue(player.performCommand("lg leave"));
        server.getScheduler().performTicks(20);
        assertEquals(0, player.saves);
        assertEquals(adjusted, Files.readString(journal.toPath()));
        assertFalse(player.getInventory().contains(Material.EMERALD));
        Location exit = original.clone();
        exit.setWorld(server.addSimpleWorld("return_world"));
        server.getScheduler().performTicks(20);
        assertRestoredAt(exit);
    }

    @ParameterizedTest @ValueSource(strings = {"join course", "revert", "restart", "admin set-checkpoint course Runner one teleport"})
    void leaveDuringTeleportRestoresAfterTheDestinationIsApplied(String command) {
        if (!command.startsWith("join")) {
            assertTrue(player.performCommand("lg join course"));
            assertTrue(journal.isFile());
        }
        server.getPluginManager().registerEvents(new Listener() {
            @EventHandler public void leaveOnEntry(PlayerTeleportEvent event) {
                if (!original.equals(event.getTo())) player.performCommand("lg leave");
            }
        }, plugin);
        assertTrue(player.performCommand("lg " + command));
        assertRestored();
    }

    @Test void blockedReturnAfterNestedLeaveKeepsTheJournalUntilRetry() {
        assertTrue(player.performCommand("lg join course"));
        server.getPluginManager().registerEvents(new Listener() {
            boolean blocked;
            @EventHandler public void leaveAndBlockOnce(PlayerTeleportEvent event) {
                if (!original.equals(event.getTo())) player.performCommand("lg leave");
                else if (!blocked) { event.setCancelled(true); blocked = true; }
            }
        }, plugin);
        assertTrue(player.performCommand("lg revert"));
        assertEquals(0, player.saves);
        assertTrue(journal.isFile());
        assertFalse(player.getInventory().contains(Material.EMERALD));
        server.getScheduler().performTicks(20);
        assertRestored();
    }

    private void assertRestored() {
        assertRestoredAt(original);
    }

    private void assertRestoredAt(Location destination) {
        assertEquals(1, player.saves);
        assertFalse(journal.exists());
        assertEquals(destination, player.getLocation());
        assertEquals(13, player.getLevel());
        assertEquals(36, player.getFireTicks());
        assertEquals(4, player.getFallDistance());
        assertEquals(ItemStack.of(Material.EMERALD, 2), player.getInventory().getItem(5));
    }
}
