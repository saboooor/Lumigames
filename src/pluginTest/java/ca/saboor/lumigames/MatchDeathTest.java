package ca.saboor.lumigames;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import net.kyori.adventure.text.Component;
import org.bukkit.*;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.damage.DamageType;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockbukkit.mockbukkit.*;
import org.mockbukkit.mockbukkit.damage.DamageSourceMock;
import org.mockbukkit.mockbukkit.entity.PlayerMock;
import static org.junit.jupiter.api.Assertions.*;

class MatchDeathTest {
    private static class Contestant extends PlayerMock {
        int saves;
        Contestant(ServerMock server, String name) { super(server, name); }
        @Override public void saveData() { saves++; }
    }

    private ServerMock server;
    private Plugin plugin;
    private Contestant winner, victim;
    private File progress;

    @BeforeEach void startMatch() throws Exception {
        server = MockBukkit.mock();
        World world = server.addSimpleWorld("world");
        plugin = MockBukkit.loadJar(System.getProperty("lumigames.jar"));
        var yaml = new YamlConfiguration();
        yaml.set("duel.mode", "LIVES"); yaml.set("duel.enabled", true);
        yaml.set("duel.corner1", new Location(world, 0, 0, 0));
        yaml.set("duel.corner2", new Location(world, 20, 100, 20));
        yaml.set("duel.lobby", new Location(world, 3, 65, 3));
        Location start = new Location(world, 5, 65, 5);
        yaml.set("duel.start", start);
        yaml.set("duel.countdown", 0);
        yaml.save(new File(plugin.getDataFolder(), "arenas.yml"));
        progress = new File(plugin.getDataFolder(), "progress.yml");
        server.getPluginManager().enablePlugin(plugin);
        winner = new Contestant(server, "Winner");
        victim = new Contestant(server, "Victim");
        for (var player : List.of(winner, victim)) {
            server.addPlayer(player);
            player.addAttachment(plugin, "lumigames.play", true);
            assertTrue(player.teleport(new Location(world, 45, 70, 30)));
            assertTrue(player.performCommand("lg join duel"));
        }
        server.getScheduler().performTicks(20);
        for (var player : List.of(winner, victim)) assertEquals(start, player.getLocation());
        victim.setKiller(winner);
    }

    @AfterEach void stop() { MockBukkit.unmock(); }

    private PlayerDeathEvent death() {
        var source = new DamageSourceMock(DamageType.PLAYER_ATTACK, winner, winner, null);
        var drops = new ArrayList<>(List.of(ItemStack.of(Material.STONE)));
        return new PlayerDeathEvent(victim, source, drops, 4, Component.empty(), true);
    }

    @ParameterizedTest @EnumSource(value = EventPriority.class, names = {"NORMAL", "HIGHEST"})
    void cancelledDeathKeepsTheDuelRunningUntilAnAcceptedDeath(EventPriority priority) throws Exception {
        var cancelled = death();
        server.getPluginManager().registerEvent(PlayerDeathEvent.class, new Listener() {}, priority,
            (listener, event) -> { if (event == cancelled) cancelled.setCancelled(true); }, plugin);
        server.getPluginManager().callEvent(cancelled);
        assertTrue(cancelled.isCancelled());
        server.getScheduler().performTicks(20);
        assertFalse(progress.exists(), "A cancelled death must not publish a winner");
        assertEquals(0, winner.saves); assertEquals(0, victim.saves);
        verifyDecisiveDeath(death());
    }

    @Test void reinstatedDeathProtectsTemporaryGearAndAwardsOnlyOnce() throws Exception {
        var accepted = death();
        server.getPluginManager().registerEvent(PlayerDeathEvent.class, new Listener() {}, EventPriority.NORMAL,
            (listener, event) -> accepted.setCancelled(true), plugin);
        server.getPluginManager().registerEvent(PlayerDeathEvent.class, new Listener() {}, EventPriority.HIGHEST,
            (listener, event) -> accepted.setCancelled(false), plugin);
        verifyDecisiveDeath(accepted);
    }

    @ParameterizedTest @EnumSource(value = EventPriority.class, names = {"NORMAL", "HIGHEST"})
    void aRestartDuringDeathCannotChargeTheReplacementMatch(EventPriority priority) throws Exception {
        winner.addAttachment(plugin, "lumigames.admin", true);
        var old = death();
        server.getPluginManager().registerEvent(PlayerDeathEvent.class, new Listener() {}, priority,
            (listener, event) -> {
                if (event != old) return;
                winner.performCommand("lg admin stop duel");
                winner.performCommand("lg join duel");
                victim.performCommand("lg join duel");
                winner.performCommand("lg admin start duel");
            }, plugin);
        server.getPluginManager().callEvent(old);
        assertFalse(progress.exists(), "Stopping the first match must not award a win");
        assertEquals(1, winner.saves); assertEquals(1, victim.saves);
        assertEquals(GameMode.ADVENTURE, winner.getGameMode());
        assertEquals(GameMode.ADVENTURE, victim.getGameMode());
        verifyDecisiveDeath(death());
    }

    private void verifyDecisiveDeath(PlayerDeathEvent accepted) throws Exception {
        int saves = winner.saves;
        server.getPluginManager().callEvent(accepted);
        assertFalse(accepted.isCancelled());
        assertTrue(accepted.getKeepInventory()); assertTrue(accepted.getKeepLevel());
        assertTrue(accepted.getDrops().isEmpty()); assertEquals(0, accepted.getDroppedExp());
        assertEquals(saves + 1, winner.saves); assertEquals(saves + 1, victim.saves);
        var results = new YamlConfiguration();
        results.load(progress);
        assertEquals(1, results.getInt(winner.getUniqueId() + ".duel.wins"));
        assertEquals(1, results.getInt(winner.getUniqueId() + ".duel.kills"));
        assertEquals(1, results.getInt(victim.getUniqueId() + ".duel.deaths"));
    }
}
