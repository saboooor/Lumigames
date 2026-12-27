package ca.saboor.lumigames;

import java.io.File;
import net.kyori.adventure.text.Component;
import org.bukkit.*;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockbukkit.mockbukkit.*;
import org.mockbukkit.mockbukkit.entity.PlayerMock;
import static org.junit.jupiter.api.Assertions.*;

class PluginLifecycleTest {
    // MockBukkit does not implement saving player data to disk.
    static class TestPlayer extends PlayerMock {
        int saves;
        TestPlayer(ServerMock server) { super(server, "Runner"); }
        @Override public void saveData() { saves++; }
    }

    @AfterEach void close() { MockBukkit.unmock(); }

    @Test void loadsPluginAndRegistersAliases() {
        var server = MockBukkit.mock();
        server.addSimpleWorld("world");
        var plugin = MockBukkit.loadJar(System.getProperty("lumigames.jar"));
        server.getPluginManager().enablePlugin(plugin);
        assertTrue(plugin.isEnabled());
        var command = server.getPluginCommand("lumigames");
        assertNotNull(command);
        assertSame(plugin, command.getPlugin());
        for (String alias : new String[]{"lg", "mg", "minigame"}) assertSame(command, server.getPluginCommand(alias));
        assertTrue(new File(plugin.getDataFolder(), "config.yml").isFile());
    }

    enum Exit { COMMAND, BLOCKED_RETURN, SHUTDOWN }

    @ParameterizedTest @EnumSource(Exit.class)
    void restoresPlayerStateAndRemovesRecoveryFile(Exit exit) throws Exception {
        var server = MockBukkit.mock();
        World world = server.addSimpleWorld("world");
        var plugin = MockBukkit.loadJar(System.getProperty("lumigames.jar"));
        var yaml = new YamlConfiguration();
        yaml.set("course.mode", "SOLO"); yaml.set("course.enabled", true);
        yaml.set("course.corner1", new Location(world, 0, 0, 0));
        yaml.set("course.corner2", new Location(world, 20, 100, 20));
        Location start = new Location(world, 5, 65, 5);
        yaml.set("course.start", start);
        yaml.save(new File(plugin.getDataFolder(), "arenas.yml"));
        server.getPluginManager().enablePlugin(plugin);
        TestPlayer player = new TestPlayer(server); server.addPlayer(player);
        player.addAttachment(plugin, "lumigames.play", true);
        server.getScheduler().performOneTick();
        Location original = new Location(world, 40, 70, 40, 90, -5);
        assertTrue(player.teleport(original));
        ItemStack item = ItemStack.of(Material.DIAMOND, 3);
        item.editMeta(meta -> meta.displayName(Component.text("Keep me")));
        player.getInventory().setItem(4, item.clone()); player.setLevel(17);
        File recovery = new File(plugin.getDataFolder(), "recovery/" + player.getUniqueId() + ".yml");

        assertTrue(player.performCommand("lg join course"));
        assertTrue(recovery.isFile(), () -> "Join failed. " + player.nextComponentMessage());
        assertEquals(start, player.getLocation());
        assertFalse(player.getInventory().contains(Material.DIAMOND));
        assertEquals(0, player.getLevel());
        switch (exit) {
            case COMMAND -> assertTrue(player.performCommand("mg leave"));
            case BLOCKED_RETURN -> {
                server.getPluginManager().registerEvents(new Listener() {
                    boolean blocked;
                    @EventHandler public void cancelOnce(PlayerTeleportEvent event) {
                        if (!blocked) { event.setCancelled(true); blocked = true; }
                    }
                }, plugin);
                assertTrue(player.performCommand("mg leave"));
                assertEquals(0, player.saves); assertTrue(recovery.isFile());
                server.getScheduler().performTicks(20);
            }
            case SHUTDOWN -> server.getPluginManager().disablePlugin(plugin);
        }
        assertEquals(1, player.saves); assertFalse(recovery.exists());
        assertEquals(original, player.getLocation()); assertEquals(17, player.getLevel());
        assertEquals(item, player.getInventory().getItem(4));
    }
}
