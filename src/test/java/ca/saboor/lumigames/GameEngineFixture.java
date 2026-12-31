package ca.saboor.lumigames;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;
import static org.mockito.Mockito.*;

abstract class GameEngineFixture {
    @TempDir Path dir;
    Lumigames plugin;
    Store store;
    GameEngine engine;
    World world;
    MockedStatic<Bukkit> bukkit;
    Arena arena;
    @BeforeEach void setup() throws Exception {
        world = mock(World.class); when(world.getName()).thenReturn("world"); when(world.getUID()).thenReturn(UUID.randomUUID());
        bukkit = mockStatic(Bukkit.class);
        bukkit.when(() -> Bukkit.getWorld("world")).thenReturn(world);
        bukkit.when(() -> Bukkit.getWorld(world.getUID())).thenReturn(world);
        plugin = mock(Lumigames.class); when(plugin.getDataFolder()).thenReturn(dir.toFile());
        when(plugin.getConfig()).thenReturn(new YamlConfiguration()); when(plugin.getLogger()).thenReturn(Logger.getAnonymousLogger());
        store = new Store(plugin); store.load(); engine = new GameEngine(plugin, store);
        plugin.store = store; plugin.engine = engine;
        arena = new Arena("parkour", Arena.Mode.SOLO);
        arena.corner1 = new Location(world, 0, 0, 0); arena.corner2 = new Location(world, 20, 100, 20);
        arena.start = new Location(world, 1.5, 65, 1.5); arena.enabled = true;
        store.arenas.put(arena.id, arena);
    }
    @AfterEach void close() { bukkit.close(); }
    Player player() {
        Player p = mock(Player.class); UUID id = UUID.randomUUID();
        when(p.getUniqueId()).thenReturn(id); when(p.getName()).thenReturn("Player");
        when(p.hasPermission(anyString())).thenReturn(true); when(p.isOnline()).thenReturn(true);
        when(p.getLocation()).thenReturn(new Location(world, 50, 70, 50)); when(p.getWorld()).thenReturn(world);
        var mode = new AtomicReference<>(GameMode.SURVIVAL);
        when(p.getGameMode()).thenAnswer(call -> mode.get());
        doAnswer(call -> { mode.set(call.getArgument(0)); return null; }).when(p).setGameMode(any(GameMode.class));
        when(p.getHealth()).thenReturn(16.0);
        when(p.getFoodLevel()).thenReturn(17); when(p.getSaturation()).thenReturn(4f);
        when(p.getFlySpeed()).thenReturn(.1f); when(p.getWalkSpeed()).thenReturn(.2f);
        when(p.getRemainingAir()).thenReturn(300); when(p.getActivePotionEffects()).thenReturn(List.of());
        when(p.getPassengers()).thenReturn(List.of());
        AttributeInstance health = mock(AttributeInstance.class); when(health.getValue()).thenReturn(20.0);
        when(p.getAttribute(Attribute.MAX_HEALTH)).thenReturn(health);
        PlayerInventory inventory = mock(PlayerInventory.class); when(p.getInventory()).thenReturn(inventory);
        when(inventory.getSize()).thenReturn(41);
        when(inventory.getContents()).thenReturn(new org.bukkit.inventory.ItemStack[41]);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(true);
        bukkit.when(() -> Bukkit.getPlayer(id)).thenReturn(p);
        return p;
    }
}
