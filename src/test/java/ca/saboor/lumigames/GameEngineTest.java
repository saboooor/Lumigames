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
import java.util.logging.Logger;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class GameEngineTest {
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
        when(p.getGameMode()).thenReturn(GameMode.SURVIVAL); when(p.getHealth()).thenReturn(16.0);
        when(p.getFoodLevel()).thenReturn(17); when(p.getSaturation()).thenReturn(4f);
        when(p.getFlySpeed()).thenReturn(.1f); when(p.getWalkSpeed()).thenReturn(.2f);
        when(p.getRemainingAir()).thenReturn(300); when(p.getActivePotionEffects()).thenReturn(List.of());
        when(p.getPassengers()).thenReturn(List.of());
        AttributeInstance health = mock(AttributeInstance.class); when(health.getValue()).thenReturn(20.0);
        when(p.getAttribute(Attribute.MAX_HEALTH)).thenReturn(health);
        PlayerInventory inventory = mock(PlayerInventory.class); when(p.getInventory()).thenReturn(inventory);
        when(inventory.getContents()).thenReturn(new org.bukkit.inventory.ItemStack[41]);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(true);
        bukkit.when(() -> Bukkit.getPlayer(id)).thenReturn(p);
        return p;
    }
    @Test void joinPersistsRecoveryBeforeInventoryIsCleared() throws Exception {
        Player p = player();
        PlayerInventory inventory = p.getInventory();
        doAnswer(call -> { assertTrue(engine.recovery(p.getUniqueId()).exists()); return null; }).when(inventory).clear();
        engine.join(p, arena, false);
        assertNotNull(engine.session(p)); assertTrue(engine.recovery(p.getUniqueId()).exists());
        var yaml = DataFiles.read(engine.recovery(p.getUniqueId()));
        assertEquals(16, yaml.getDouble("snapshot.health"));
        assertEquals(50, yaml.getLocation("return").getBlockX());
    }
    @Test void rejectedSoloSpectatorLeavesArenaEditable() {
        Player p = player();
        engine.join(p, arena, true);
        assertTrue(engine.matches.isEmpty());
        assertFalse(engine.pending(p));
        assertDoesNotThrow(() -> new GameCommands(plugin).editable(arena));
    }
    @Test void soloEntryOnlyTeleportsAndEquipsOnce() {
        Player p = player();
        engine.join(p, arena, false);
        verify(p).teleport(arena.start, TeleportCause.PLUGIN);
        verify(p.getInventory()).clear();
        verify(p).showTitle(any(net.kyori.adventure.title.Title.class));
        assertEquals(1, store.stat(p.getUniqueId(), arena.id, "plays"));
    }
    @Test void lateJoinSkipsLobbyAndSpectatorDoesNotReceiveAPlay() {
        arena.mode = Arena.Mode.KILLS; arena.minPlayers = 2; arena.lateJoin = true;
        arena.lobby = new Location(world, 3, 65, 2);
        Player first = player(), second = player(), late = player(), observer = player();
        engine.join(first, arena, false); engine.join(second, arena, false);
        verify(first).teleport(arena.lobby, TeleportCause.PLUGIN);
        verify(first, never()).showTitle(any(net.kyori.adventure.title.Title.class));
        engine.start(engine.match(arena));
        engine.join(late, arena, false); engine.join(observer, arena, true);
        verify(late).teleport(arena.start, TeleportCause.PLUGIN);
        verify(late, never()).teleport(arena.lobby, TeleportCause.PLUGIN);
        verify(late.getInventory()).clear();
        verify(late).showTitle(any(net.kyori.adventure.title.Title.class));
        verify(observer, never()).showTitle(any(net.kyori.adventure.title.Title.class));
        assertEquals(0, store.stat(observer.getUniqueId(), arena.id, "plays"));
    }
    @Test void leaveDuringEntryTeleportDoesNotReequipAfterRestoration() {
        Player p = player();
        when(p.teleport(eq(arena.start), eq(TeleportCause.PLUGIN))).thenAnswer(call -> { engine.leave(p); return true; });
        engine.join(p, arena, false);
        assertFalse(engine.pending(p));
        verify(p.getInventory(), never()).clear();
        verify(p).saveData();
        assertEquals(0, store.stat(p.getUniqueId(), arena.id, "plays"));
    }
    @Test void stoppingDuringFirstSpawnCannotTeleportLaterPlayersBackIntoTheArena() {
        arena.mode = Arena.Mode.KILLS; arena.minPlayers = 2; arena.lobby = new Location(world, 3, 65, 3);
        Player first = player(), next = player();
        engine.join(first, arena, false); engine.join(next, arena, false);
        Match match = engine.match(arena);
        clearInvocations(next, next.getInventory());
        when(first.teleport(arena.start, TeleportCause.PLUGIN)).thenAnswer(call -> {
            engine.end(match, Set.of());
            return true;
        });
        engine.start(match);
        verify(next).saveData();
        verify(next, never()).teleport(arena.start, TeleportCause.PLUGIN);
        verify(next.getInventory(), never()).clear();
        assertFalse(engine.pending(next)); assertTrue(engine.matches.isEmpty());
    }
    @Test void leaveDuringPreparationCannotOverwriteRestoredStateWithTheKit() {
        Player p = player();
        doAnswer(call -> { engine.leave(p); return null; }).when(p).setGameMode(GameMode.ADVENTURE);
        engine.join(p, arena, false);
        assertFalse(engine.pending(p));
        var order = inOrder(p.getInventory(), p);
        order.verify(p).saveData();
        order.verify(p.getInventory(), never()).setContents(any());
        verify(p, never()).showTitle(any(net.kyori.adventure.title.Title.class));
        assertEquals(0, store.stat(p.getUniqueId(), arena.id, "plays"));
    }
    @Test void failedPreparationRestoresPlayerAndReleasesArena() {
        Player p = player();
        PlayerInventory inventory = p.getInventory();
        doThrow(new IllegalStateException("loadout failed")).when(inventory).clear();
        engine.join(p, arena, false);
        assertFalse(engine.pending(p));
        assertTrue(engine.matches.isEmpty());
        verify(p).saveData();
        assertEquals(0, store.stat(p.getUniqueId(), arena.id, "plays"));
    }
    @Test void leaveRestoresOriginalLocationInventoryAndPlayerData() {
        Player p = player(); engine.join(p, arena, false); clearInvocations(p, p.getInventory());
        engine.leave(p);
        assertNull(engine.session(p)); assertFalse(engine.recovery(p.getUniqueId()).exists());
        verify(p).teleport(new Location(world, 50, 70, 50), TeleportCause.PLUGIN);
        verify(p.getInventory()).setContents(any()); verify(p).setGameMode(GameMode.SURVIVAL); verify(p).setHealth(16);
        verify(p).saveData();
    }
    @Test void blockedReturnRetainsRecoveryAndRetries() {
        Player p = player(); engine.join(p, arena, false);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(false);
        engine.leave(p);
        assertTrue(engine.session(p).restoring); assertTrue(engine.recovery(p.getUniqueId()).exists());
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(true);
        engine.tick(); assertNull(engine.session(p)); assertFalse(engine.recovery(p.getUniqueId()).exists());
    }
    @Test void disconnectWithFailedReturnIsRecoveredAfterRestart() throws Exception {
        Player p = player(); engine.join(p, arena, false);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(false);
        engine.disconnect(p); assertNull(engine.session(p)); assertTrue(engine.recovery(p.getUniqueId()).exists());
        GameEngine restarted = new GameEngine(plugin, store);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(true);
        restarted.recover(p); assertFalse(restarted.recovery(p.getUniqueId()).exists()); verify(p).setHealth(16);
    }
    @Test void blockedLoginRecoveryRetriesWithoutALiveSession() {
        Player p = player(); engine.join(p, arena, false);
        GameEngine restarted = new GameEngine(plugin, store);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(false, true);
        restarted.recover(p);
        assertNull(restarted.session(p));
        assertTrue(restarted.pending(p));
        verify(p, never()).saveData();
        restarted.tick();
        assertFalse(restarted.pending(p));
        assertFalse(restarted.recovery(p.getUniqueId()).exists());
        restarted.tick();
        verify(p, times(1)).saveData();
    }
    @Test void loginRetryUsesTheReplacementJournalInsteadOfDeletingItWithStaleState() throws Exception {
        Player p = player(); engine.join(p, arena, false);
        GameEngine restarted = new GameEngine(plugin, store);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(false, true);
        restarted.recover(p);
        var file = restarted.recovery(p.getUniqueId());
        var corrected = DataFiles.read(file);
        corrected.set("snapshot.health", 12.0);
        DataFiles.save(corrected, file);
        restarted.tick();
        verify(p).setHealth(12.0); verify(p).saveData();
        assertFalse(restarted.pending(p));
    }
    @Test void loginRetryNeverOverwritesACorruptReplacement() throws Exception {
        Player p = player(); engine.join(p, arena, false);
        GameEngine restarted = new GameEngine(plugin, store);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(false, true);
        restarted.recover(p);
        var file = restarted.recovery(p.getUniqueId()).toPath();
        Files.writeString(file, "snapshot: {}");
        restarted.tick(); restarted.tick();
        verify(p, never()).saveData();
        assertEquals("snapshot: {}", Files.readString(file));
        assertTrue(restarted.pending(p));
    }
    @Test void loginSaveCallbackCannotDeleteANewerRecoveryFile() throws Exception {
        Player p = player(); engine.join(p, arena, false);
        GameEngine restarted = new GameEngine(plugin, store);
        var file = restarted.recovery(p.getUniqueId());
        var corrected = DataFiles.read(file);
        corrected.set("snapshot.health", 12.0);
        doAnswer(call -> { DataFiles.save(corrected, file); return null; }).doNothing().when(p).saveData();
        restarted.recover(p);
        assertTrue(file.exists());
        restarted.tick();
        verify(p).setHealth(12.0); assertFalse(restarted.pending(p));
    }
    @Test void loginRetryKeepsJournalUntilPlayerSaveSucceeds() {
        Player p = player(); engine.join(p, arena, false);
        GameEngine restarted = new GameEngine(plugin, store);
        doThrow(new IllegalStateException("save failed")).doNothing().when(p).saveData();
        restarted.recover(p);
        assertTrue(restarted.pending(p));
        restarted.tick();
        assertFalse(restarted.pending(p));
        verify(p, times(2)).saveData();
    }
    @Test void disconnectStopsLoginRetriesUntilNextLogin() {
        Player p = player(); engine.join(p, arena, false);
        GameEngine restarted = new GameEngine(plugin, store);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(false);
        restarted.recover(p);
        restarted.disconnect(p);
        clearInvocations(p);
        restarted.tick();
        verify(p, never()).teleport(any(Location.class), any(TeleportCause.class));
        assertTrue(restarted.recovery(p.getUniqueId()).exists());
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(true);
        restarted.recover(p);
        assertFalse(restarted.pending(p));
    }
    @Test void failedRecoverySaveNeverChangesInventory() throws Exception {
        Player p = player(); Files.writeString(dir.resolve("recovery"), "not a directory");
        engine.join(p, arena, false);
        assertTrue(engine.matches.isEmpty());
        assertNull(engine.session(p)); verify(p.getInventory(), never()).clear();
        verify(p, never()).teleport(any(Location.class), any(TeleportCause.class));
    }
    @Test void ordinaryEventChecksProbeForRecoveryOnlyOncePerConnection() {
        Player p = player(); UUID id = p.getUniqueId();
        GameEngine tracked = spy(engine);
        java.io.File journal = mock(java.io.File.class);
        doReturn(journal).when(tracked).recovery(id);
        for (int i = 0; i < 1000; i++) assertFalse(tracked.pending(p));
        verify(journal).exists();
        tracked.disconnect(p);
        when(journal.exists()).thenReturn(true);
        assertTrue(tracked.pending(p));
    }
    @Test void cachedAbsenceNeverMasksAFailedReturn() {
        Player p = player();
        assertFalse(engine.pending(p));
        engine.join(p, arena, false);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(false);
        engine.disconnect(p);
        assertTrue(engine.pending(p));
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(true);
        engine.recover(p);
        assertFalse(engine.pending(p));
    }
    @Test void explicitRecoveryAndJoinRecheckNewFilesBeforeTrustingACachedMiss() throws Exception {
        Player p = player();
        assertFalse(engine.pending(p));
        Path recovery = engine.recovery(p.getUniqueId()).toPath();
        Files.createDirectories(recovery.getParent());
        Files.writeString(recovery, "invalid: true");
        engine.join(p, arena, false);
        assertNull(engine.session(p));
        assertTrue(engine.pending(p));
        Files.delete(recovery);
        assertFalse(engine.pending(p));
        Files.writeString(recovery, "invalid: true");
        engine.recover(p);
        assertTrue(engine.pending(p));
        verify(p.getInventory(), never()).clear();
    }
    @Test void duplicateJoinCannotOverwriteOriginalSnapshot() throws Exception {
        Player p = player(); engine.join(p, arena, false);
        String recovery = Files.readString(engine.recovery(p.getUniqueId()).toPath());
        engine.join(p, arena, false);
        assertEquals(recovery, Files.readString(engine.recovery(p.getUniqueId()).toPath()));
    }
    @Test void inventoryCloseCannotReenterJoinAndReplaceTheOriginalSnapshot() throws Exception {
        Player p = player();
        doAnswer(call -> {
            engine.join(p, arena, false);
            return null;
        }).doNothing().when(p).closeInventory();
        doAnswer(call -> { when(p.getLocation()).thenReturn(arena.start); return true; })
            .when(p).teleport(any(Location.class), eq(TeleportCause.PLUGIN));
        engine.join(p, arena, false);
        assertEquals(50, DataFiles.read(engine.recovery(p.getUniqueId())).getLocation("return").getBlockX());
        assertEquals(1, store.stat(p.getUniqueId(), arena.id, "plays"));
        verify(p).closeInventory();
        engine.leave(p); engine.join(p, arena, false);
        assertEquals(2, store.stat(p.getUniqueId(), arena.id, "plays"));
    }
    @Test void inventoryCloseCannotOverbookTheLastSlot() {
        arena.maxPlayers = 1;
        Player first = player(), other = player();
        doAnswer(call -> { engine.join(other, arena, false); return null; }).when(first).closeInventory();
        engine.join(first, arena, false);
        assertNotNull(engine.session(other));
        assertFalse(engine.pending(first)); verify(first.getInventory(), never()).clear();
        assertEquals(1, engine.players(engine.match(arena)).size());
    }
    @Test void inventoryCloseCannotJoinAMatchThatJustEnded() {
        Player first = player(), other = player();
        engine.join(first, arena, false);
        Match old = engine.match(arena);
        doAnswer(call -> { engine.end(old, Set.of()); return null; }).when(other).closeInventory();
        engine.join(other, arena, false);
        assertFalse(engine.pending(other)); assertTrue(engine.matches.isEmpty());
        verify(other.getInventory(), never()).clear();
    }
    @Test void inventoryCloseDisconnectAbortsEntryWithoutLockingFutureJoins() {
        Player p = player();
        doAnswer(call -> { when(p.isOnline()).thenReturn(false); return null; }).doNothing().when(p).closeInventory();
        engine.join(p, arena, false);
        assertFalse(engine.pending(p)); assertTrue(engine.matches.isEmpty()); verify(p.getInventory(), never()).clear();
        when(p.isOnline()).thenReturn(true);
        engine.join(p, arena, false);
        assertNotNull(engine.session(p));
    }
    @Test void inventoryCloseFailureDoesNotPreventAnotherEntryAttempt() {
        Player p = player();
        var failure = new IllegalStateException("Inventory unavailable");
        doThrow(failure).doNothing().when(p).closeInventory();
        engine.join(p, arena, false);
        assertFalse(engine.pending(p)); verify(p.getInventory(), never()).clear();
        assertTrue(engine.matches.isEmpty());
        verify(plugin).failure(eq(p), contains("Join cancelled"), same(failure));
        engine.join(p, arena, false);
        assertNotNull(engine.session(p));
    }
    @Test void checkpointsAreOrderedPersistedAndResumed() throws Exception {
        Player p = player(); arena.checkpoints.put("one", new Location(world, 3, 65, 3)); arena.checkpoints.put("two", new Location(world, 5, 65, 5));
        engine.join(p, arena, false); engine.checkpoint(p, "two"); assertNull(engine.session(p).checkpoint);
        engine.checkpoint(p, "one"); assertEquals("one", store.checkpoint(p.getUniqueId(), arena.id));
        engine.checkpoint(p, "one"); assertEquals("one", engine.session(p).checkpoint);
        engine.leave(p);
        Store reloaded = new Store(plugin); reloaded.load(); assertEquals("one", reloaded.checkpoint(p.getUniqueId(), arena.id));
        engine.join(p, arena, false); assertEquals(new Location(world, 3, 65, 3), engine.spawn(engine.session(p)));
    }
    @Test void courseDialogsShowSavedProgressAndTheNextRequiredStage() throws Exception {
        Player p = player();
        arena.checkpoints.put("z", new Location(world, 3, 65, 3)); arena.checkpoints.put("a", new Location(world, 5, 65, 5));
        store.checkpoint(p.getUniqueId(), arena.id, "z", 42000);
        Menus menus = spy(new Menus(plugin));
        doNothing().when(menus).show(eq(p), anyString(), anyString(), anyList());
        menus.detail(p, arena);
        verify(menus).show(eq(p), eq(arena.name), argThat(text -> text.contains("Saved · 42s")
            && text.contains("1/2 · z") && text.contains("Next checkpoint · a")), anyList());
        engine.join(p, arena, false); engine.finish(p);
        verify(plugin).error(p, "Visit checkpoint a before finishing.");
        engine.checkpoint(p, "a"); menus.playing(p, engine.session(p));
        verify(menus).show(eq(p), eq(arena.name), argThat(text -> text.contains("Elapsed")
            && text.contains("2/2 · a") && text.contains("Next · Finish")), anyList());
    }
    @Test void coursePreviewIgnoresDeletedExpiredAndRaceSaves() throws Exception {
        Player p = player(); arena.checkpoints.put("first", new Location(world, 3, 65, 3));
        Menus menus = spy(new Menus(plugin));
        doNothing().when(menus).show(eq(p), anyString(), anyString(), anyList());
        store.checkpoint(p.getUniqueId(), arena.id, "gone", 2000); menus.detail(p, arena);
        store.checkpoint(p.getUniqueId(), arena.id, "first", arena.duration * 1000L); menus.detail(p, arena);
        arena.mode = Arena.Mode.RACE; store.checkpoint(p.getUniqueId(), arena.id, "first", 2000); menus.detail(p, arena);
        verify(menus, times(3)).show(eq(p), eq(arena.name), argThat(text -> text.contains("0/1")
            && text.contains("Next checkpoint · first") && !text.contains("Saved ·")), anyList());
        assertEquals("first", store.checkpoint(p.getUniqueId(), arena.id));
        arena.mode = Arena.Mode.SOLO; arena.duration = 0; menus.detail(p, arena);
        verify(menus).show(eq(p), eq(arena.name), contains("Saved · 2s"), anyList());
    }
    @Test void expiredPreviewAndActualJoinAgreeAtTheTimeLimit() throws Exception {
        Player p = player(); arena.checkpoints.put("first", new Location(world, 3, 65, 3));
        store.checkpoint(p.getUniqueId(), arena.id, "first", arena.duration * 1000L);
        Menus menus = spy(new Menus(plugin));
        doNothing().when(menus).show(eq(p), anyString(), anyString(), anyList());
        menus.detail(p, arena);
        verify(menus).show(eq(p), eq(arena.name), contains("Next checkpoint · first"), anyList());
        engine.join(p, arena, false);
        assertEquals(arena.start, engine.spawn(engine.session(p)));
        engine.tick(); assertNotNull(engine.session(p));
    }
    @Test void raceControlsOnlyShowElapsedTimeForActiveRacers() {
        arena.mode = Arena.Mode.RACE; arena.minPlayers = 2; arena.lobby = arena.start;
        Player a = player(), b = player(), observer = player();
        Menus menus = spy(new Menus(plugin));
        doNothing().when(menus).show(any(Player.class), anyString(), anyString(), anyList());
        engine.join(a, arena, false); engine.join(b, arena, false); engine.join(observer, arena, true);
        menus.playing(a, engine.session(a));
        verify(menus).show(eq(a), eq(arena.name), contains("Each race starts fresh."), anyList());
        engine.start(engine.match(arena));
        menus.playing(a, engine.session(a)); menus.playing(observer, engine.session(observer));
        verify(menus).show(eq(a), eq(arena.name), argThat(text -> text.contains("Elapsed")
            && text.contains("Next · Finish") && !text.contains("0/0")), anyList());
        verify(menus).show(eq(observer), eq(arena.name), eq("Spectating"), anyList());
    }
    @Test void finishCannotSkipCheckpointsAndClearsProgressAfterWin() {
        Player p = player(); arena.checkpoints.put("one", new Location(world, 3, 65, 3));
        engine.join(p, arena, false); engine.finish(p); assertNotNull(engine.session(p)); assertEquals(0, store.stat(p.getUniqueId(), arena.id, "wins"));
        engine.checkpoint(p, "one"); engine.finish(p);
        assertNull(engine.session(p)); assertEquals(1, store.stat(p.getUniqueId(), arena.id, "wins")); assertNull(store.checkpoint(p.getUniqueId(), arena.id));
        engine.finish(p); assertEquals(1, store.stat(p.getUniqueId(), arena.id, "wins"));
    }
    @Test void failedResultSaveKeepsPriorBestAndLinkedProgressThroughNextSave() throws Exception {
        UUID id = UUID.randomUUID();
        Location spawn = new Location(world, 2.5, 64, 4.5);
        store.win(id, arena.id, 8000);
        store.checkpoint(id, arena.id, "one", spawn, 1234);
        store.increment(id, arena.id, "plays");
        Path file = dir.resolve("progress.yml");
        Files.delete(file);
        Files.createDirectory(file);
        assertThrows(java.io.IOException.class, () -> store.win(id, arena.id, 5000));
        assertEquals(1, store.stat(id, arena.id, "wins"));
        assertEquals("one", store.checkpoint(id, arena.id));

        Files.delete(file);
        store.save();
        Store loaded = new Store(plugin); loaded.load();
        assertEquals(8000, loaded.stat(id, arena.id, "best-ms"));
        assertEquals(1, loaded.stat(id, arena.id, "wins"));
        assertEquals(1, loaded.stat(id, arena.id, "plays"));
        assertEquals("one", loaded.checkpoint(id, arena.id));
        assertEquals(spawn, loaded.checkpointSpawn(id, arena.id));
        assertEquals(1234, loaded.elapsed(id, arena.id));
    }
    @Test void failedFirstWinCannotBeAwardedByALaterSave() throws Exception {
        Player p = player();
        arena.rewards.add("give {player} diamond");
        engine.join(p, arena, false);
        Path file = Files.createDirectory(dir.resolve("progress.yml"));
        engine.finish(p);
        verify(plugin).failure(eq(p), contains("rewards were withheld"), any(java.io.IOException.class));
        bukkit.verify(() -> Bukkit.dispatchCommand(any(), anyString()), never());
        Files.delete(file);
        store.save();
        Store loaded = new Store(plugin); loaded.load();
        assertEquals(0, loaded.stat(p.getUniqueId(), arena.id, "wins"));
        assertEquals(0, loaded.stat(p.getUniqueId(), arena.id, "best-ms"));
    }
    @Test void winningWithBlockedReturnCompletesAfterRetry() {
        Player p = player(); engine.join(p, arena, false);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(false);
        engine.finish(p); assertEquals(0, store.stat(p.getUniqueId(), arena.id, "wins"));
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(true);
        engine.tick(); assertEquals(1, store.stat(p.getUniqueId(), arena.id, "wins"));
    }
    @Test void recoveryInsideReturnTeleportCannotAwardTheSameFinishTwice() {
        Player p = player(); engine.join(p, arena, false);
        doAnswer(call -> { engine.recover(p); return true; }).doReturn(true)
            .when(p).teleport(any(Location.class), eq(TeleportCause.PLUGIN));
        engine.finish(p);
        assertEquals(1, store.stat(p.getUniqueId(), arena.id, "wins"));
        verify(p).saveData(); assertFalse(engine.pending(p));
    }
    @Test void nestedLeaveCannotConsumeTheRetryOfABlockedReturn() {
        Player p = player(); engine.join(p, arena, false);
        doAnswer(call -> { engine.leave(p); return false; }).doReturn(true)
            .when(p).teleport(any(Location.class), eq(TeleportCause.PLUGIN));
        engine.leave(p);
        assertTrue(engine.pending(p)); verify(p, never()).saveData();
        engine.tick();
        assertFalse(engine.pending(p)); verify(p).saveData();
    }
    @Test void loginRecoveryCannotReenterThroughPlayerSave() {
        Player p = player(); engine.join(p, arena, false);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(false);
        engine.disconnect(p);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(true);
        GameEngine restarted = new GameEngine(plugin, store);
        doAnswer(call -> { restarted.recover(p); return null; }).doNothing().when(p).saveData();
        restarted.recover(p);
        verify(p).saveData(); assertFalse(restarted.pending(p));
    }
    @Test void deathDefersRestorationUntilRespawn() {
        Player p = player(); engine.join(p, arena, false); when(p.isDead()).thenReturn(true);
        engine.leave(p); assertTrue(engine.recovery(p.getUniqueId()).exists()); assertTrue(engine.session(p).restoring);
        when(p.isDead()).thenReturn(false); engine.recover(p); assertNull(engine.session(p));
    }
    @Test void blockedWinSurvivesDisconnectAndOnlyPaysAfterSuccessfulRecovery() {
        Player p = player(); UUID id = p.getUniqueId();
        arena.rewards.add("give {player} diamond");
        engine.join(p, arena, false);
        engine.session(p).previousElapsed = 12345;
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(false);
        engine.finish(p);
        long finish = engine.session(p).finishTime;
        engine.disconnect(p);
        assertNull(engine.session(p)); assertTrue(engine.recovery(id).exists());
        assertEquals(0, store.stat(id, arena.id, "wins"));
        bukkit.verify(() -> Bukkit.dispatchCommand(any(), anyString()), never());
        Player reconnected = player();
        when(reconnected.getUniqueId()).thenReturn(id);
        bukkit.when(() -> Bukkit.getPlayer(id)).thenReturn(reconnected);
        when(reconnected.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(false, true);
        engine.recover(reconnected);
        assertTrue(engine.pending(reconnected)); assertEquals(0, store.stat(id, arena.id, "wins"));
        engine.tick(); engine.recover(reconnected); engine.tick();
        assertFalse(engine.pending(reconnected));
        verify(reconnected).saveData();
        assertEquals(1, store.stat(id, arena.id, "wins"));
        assertEquals(finish, store.stat(id, arena.id, "best-ms"));
        bukkit.verify(() -> Bukkit.dispatchCommand(any(), eq("give Player diamond")));
    }
    @Test void repeatedDisconnectsWhileWinningNeverApplyToALaterGame() {
        Player p = player(); UUID id = p.getUniqueId();
        engine.join(p, arena, false);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(false);
        engine.finish(p); engine.disconnect(p); engine.recover(p); engine.disconnect(p);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(true);
        engine.recover(p);
        assertEquals(1, store.stat(id, arena.id, "wins"));
        engine.join(p, arena, false);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(false, true);
        engine.disconnect(p); engine.recover(p);
        assertFalse(engine.pending(p)); assertEquals(1, store.stat(id, arena.id, "wins"));
    }
    @Test void changedRewardCommandsCannotApplyToAnEarlierDisconnectedWin() throws Exception {
        Player p = player(), admin = player();
        arena.rewards.add("give {player} gold_ingot");
        engine.join(p, arena, false);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(false);
        engine.finish(p); engine.disconnect(p);
        GameCommands commands = new GameCommands(plugin);
        commands.admin(admin, new String[]{"reward", arena.id, "clear"});
        commands.admin(admin, new String[]{"reward", arena.id, "give", "{player}", "diamond"});
        engine.recover(p); engine.disconnect(p);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(true);
        engine.recover(p);
        assertFalse(engine.pending(p)); verify(p).saveData();
        assertEquals(1, store.stat(p.getUniqueId(), arena.id, "wins"));
        bukkit.verify(() -> Bukkit.dispatchCommand(any(), anyString()), never());
    }
    @Test void replacementArenaCannotPayAnOldWinOrBlockInventoryRecovery() {
        Player p = player(); engine.join(p, arena, false);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(false);
        engine.finish(p); engine.disconnect(p);
        Arena replacement = new Arena(arena.id, Arena.Mode.SOLO);
        replacement.rewards.add("give {player} diamond"); store.arenas.put(arena.id, replacement);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(true);
        engine.recover(p);
        verify(p).saveData(); assertFalse(engine.pending(p));
        assertEquals(0, store.stat(p.getUniqueId(), arena.id, "wins"));
        bukkit.verify(() -> Bukkit.dispatchCommand(any(), anyString()), never());
    }
    @Test void raceDoesNotResumeSavedCheckpoints() throws Exception {
        arena.mode = Arena.Mode.RACE; arena.minPlayers = 2; arena.lobby = arena.start;
        Player p = player(); store.checkpoint(p.getUniqueId(), arena.id, "one", 1000);
        arena.checkpoints.put("one", new Location(world, 3, 65, 3));
        engine.join(p, arena, false); assertNull(engine.session(p).checkpoint);
    }
    @Test void raceProgressStaysInTheMatchWhileResultsStillPersist() throws Exception {
        arena.mode = Arena.Mode.RACE; arena.minPlayers = 2; arena.lobby = arena.start;
        Location[] plates = linkedPlates();
        Player a = player(), b = player();
        engine.join(a, arena, false); engine.join(b, arena, false); engine.start(engine.match(arena));
        engine.checkpoint(a, "one", plates[0]); engine.checkpoint(a, "one", plates[1]);
        engine.assignCheckpoint(b.getUniqueId(), arena, "one", plates[0]);
        assertEquals(plates[1], engine.spawn(engine.session(a)));
        assertEquals(plates[0], engine.spawn(engine.session(b)));
        assertFalse(Files.exists(dir.resolve("progress.yml")));
        assertNull(store.checkpoint(a.getUniqueId(), arena.id));
        assertNull(store.checkpoint(b.getUniqueId(), arena.id));
        engine.finish(a);
        Store loaded = new Store(plugin); loaded.load();
        assertEquals(1, loaded.stat(a.getUniqueId(), arena.id, "wins"));
        assertNull(loaded.checkpoint(b.getUniqueId(), arena.id));
        engine.join(b, arena, false);
        assertEquals(arena.start, engine.spawn(engine.session(b)));
    }
    @Test void diskFailureDoesNotPreventVisitingOrAssigningRaceStages() throws Exception {
        arena.mode = Arena.Mode.RACE; arena.minPlayers = 2; arena.lobby = arena.start;
        Location[] plates = linkedPlates(); Player a = player(), b = player();
        engine.join(a, arena, false); engine.join(b, arena, false); engine.start(engine.match(arena));
        Files.createDirectory(dir.resolve("progress.yml"));
        engine.checkpoint(a, "one", plates[0]);
        assertEquals("one", engine.session(a).checkpoint);
        engine.assignCheckpoint(a.getUniqueId(), arena, "one", plates[1]);
        assertEquals(plates[1], engine.spawn(engine.session(a)));
    }
    @Test void countdownCancelsWhenTooFewPlayersRemain() {
        arena.mode = Arena.Mode.KILLS; arena.minPlayers = 2; arena.lobby = arena.start;
        Player a = player(), b = player(); engine.join(a, arena, false); engine.join(b, arena, false);
        engine.tick(); assertEquals(Match.Phase.COUNTDOWN, engine.match(arena).phase);
        engine.leave(b); engine.tick(); assertEquals(Match.Phase.WAITING, engine.match(arena).phase);
    }
    @Test void lobbyDepartureCannotStartAnUnopposedTeamMatch() {
        arena.mode = Arena.Mode.LIVES; arena.minPlayers = 2; arena.teams = true; arena.countdown = 1;
        arena.lobby = arena.start; arena.redSpawn = new Location(world, 2, 65, 3); arena.blueSpawn = new Location(world, 14, 65, 3);
        Player first = player(), leaving = player(), last = player(), observer = player();
        for (Player p : List.of(first, leaving, last, observer)) engine.join(p, arena, p == observer);
        engine.tick(); engine.disconnect(leaving); engine.tick();
        assertEquals("red", engine.session(first).team);
        assertEquals("blue", engine.session(last).team);
        verify(last).teleport(arena.blueSpawn, TeleportCause.PLUGIN);
        engine.tick();
        assertEquals(Match.Phase.RUNNING, engine.match(arena).phase);
        assertEquals(0, store.stat(first.getUniqueId(), arena.id, "wins"));
    }
    @Test void balancedChoicesSurviveManualStart() {
        arena.mode = Arena.Mode.KILLS; arena.minPlayers = 2; arena.teams = true;
        arena.lobby = arena.start; arena.redSpawn = arena.start; arena.blueSpawn = new Location(world, 14, 65, 3);
        Player first = player(), second = player(), third = player();
        for (Player p : List.of(first, second, third)) engine.join(p, arena, false);
        new GameCommands(plugin).team(first, "blue");
        engine.start(engine.match(arena));
        assertEquals("blue", engine.session(first).team);
        assertEquals("blue", engine.session(second).team);
        assertEquals("red", engine.session(third).team);
    }
    @Test void failedTeamSpawnCannotGiveAnUncontestedWin() {
        arena.mode = Arena.Mode.LIVES; arena.minPlayers = 2; arena.teams = true;
        arena.lobby = arena.start; arena.redSpawn = arena.start; arena.blueSpawn = new Location(world, 14, 65, 3);
        Player first = player(), blocked = player(), last = player();
        for (Player p : List.of(first, blocked, last)) engine.join(p, arena, false);
        when(blocked.teleport(arena.blueSpawn, TeleportCause.PLUGIN)).thenReturn(false);
        engine.start(engine.match(arena)); engine.tick();
        assertTrue(engine.matches.isEmpty());
        assertEquals(0, store.stat(first.getUniqueId(), arena.id, "wins"));
        assertEquals(0, store.stat(last.getUniqueId(), arena.id, "wins"));
    }
    @Test void lastManStandingWinsWhenOpponentDisconnects() {
        arena.mode = Arena.Mode.LIVES; arena.minPlayers = 2; arena.lobby = arena.start;
        Player a = player(), b = player(); engine.join(a, arena, false); engine.join(b, arena, false);
        engine.start(engine.match(arena)); engine.disconnect(b); engine.tick();
        assertNull(engine.session(a)); assertEquals(1, store.stat(a.getUniqueId(), arena.id, "wins"));
    }
    @Test void observersDoNotCountTowardsStart() {
        arena.mode = Arena.Mode.KILLS; arena.minPlayers = 2; arena.lobby = arena.start;
        Player a = player(), observer = player(); engine.join(a, arena, false); engine.join(observer, arena, true);
        engine.tick(); assertEquals(Match.Phase.WAITING, engine.match(arena).phase);
    }
    @Test void leaderboardCommandOpensNamedOrCurrentArenaAndSuggestsCompletions() {
        GameCommands commands = new GameCommands(plugin); plugin.menus = mock(Menus.class); Player p = player();
        commands.onCommand(p, null, "lg", new String[]{"leaderboard", "PARKOUR"});
        verify(plugin.menus).leaderboard(p, arena);
        engine.join(p, arena, false);
        commands.onCommand(p, null, "lg", new String[]{"leaderboard"});
        verify(plugin.menus, times(2)).leaderboard(p, arena);
        assertEquals(List.of("leaderboard"), commands.onTabComplete(p, null, "lg", new String[]{"lead"}));
        assertEquals(List.of(arena.id), commands.onTabComplete(p, null, "lg", new String[]{"leaderboard", "pa"}));
    }
    @Test void leaderboardCommandRequiresPlayPermissionAndAnArena() {
        GameCommands commands = new GameCommands(plugin); plugin.menus = mock(Menus.class); Player p = player();
        commands.onCommand(p, null, "lg", new String[]{"leaderboard"});
        verify(plugin).error(p, "Specify an arena ID.");
        commands.onCommand(p, null, "lg", new String[]{"leaderboard", "missing"});
        verify(plugin).error(p, "Unknown arena: missing");
        when(p.hasPermission("lumigames.play")).thenReturn(false);
        commands.onCommand(p, null, "lg", new String[]{"leaderboard", arena.id});
        verify(plugin).error(p, "You cannot play minigames.");
        verifyNoInteractions(plugin.menus);
    }
    @Test void leaderboardBackReturnsToGameControlsDuringPlayAndDetailsOtherwise() {
        Player p = player(); plugin.commands = new GameCommands(plugin);
        Menus menus = spy(new Menus(plugin)); List<Menus.Button> actions = new ArrayList<>();
        doAnswer(call -> {
            actions.clear(); actions.addAll(call.getArgument(3)); return null;
        }).when(menus).show(eq(p), anyString(), anyString(), anyList());
        menus.leaderboard(p, arena); actions.getFirst().action().run();
        verify(menus).detail(p, arena);
        engine.join(p, arena, false); menus.leaderboard(p, arena); actions.getFirst().action().run();
        verify(menus).playing(p, engine.session(p));
        actions.stream().filter(b -> b.label().equals("Leaderboard")).findFirst().orElseThrow().action().run();
        verify(p).performCommand("lumigames leaderboard parkour");
    }
    @Test void fullMatchRejectsExtraPlayers() {
        arena.maxPlayers = 1; Player a = player(), b = player(); engine.join(a, arena, false); engine.join(b, arena, false);
        assertNull(engine.session(b)); assertFalse(engine.recovery(b.getUniqueId()).exists());
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = Arena.Mode.class, names = {"LIVES", "SPLEEF"})
    void failedOpponentSpawnCannotPayAnEliminationWin(Arena.Mode mode) {
        arena.mode = mode; arena.minPlayers = 2; arena.lobby = new Location(world, 3, 65, 3);
        arena.rewards.add("give {player} diamond");
        Player first = player(), blocked = player(), spectator = player();
        engine.join(first, arena, false); engine.join(blocked, arena, false); engine.join(spectator, arena, true);
        when(blocked.teleport(arena.start, TeleportCause.PLUGIN)).thenReturn(false);
        engine.start(engine.match(arena)); engine.tick();
        assertEquals(0, store.stat(first.getUniqueId(), arena.id, "wins"));
        bukkit.verify(() -> Bukkit.dispatchCommand(any(), anyString()), never());
        assertTrue(engine.matches.isEmpty());
        for (Player p : List.of(first, blocked, spectator)) assertFalse(engine.pending(p));
    }
    @Test void failedThirdSpawnStillAllowsTwoOpponentsToCompete() {
        arena.mode = Arena.Mode.LIVES; arena.minPlayers = 2; arena.lobby = new Location(world, 3, 65, 3);
        Player first = player(), second = player(), blocked = player();
        for (Player p : List.of(first, second, blocked)) engine.join(p, arena, false);
        when(blocked.teleport(arena.start, TeleportCause.PLUGIN)).thenReturn(false);
        engine.start(engine.match(arena)); engine.tick();
        assertTrue(engine.active(engine.session(first))); assertTrue(engine.active(engine.session(second)));
        assertFalse(engine.pending(blocked));
        engine.died(second, first);
        assertEquals(1, store.stat(first.getUniqueId(), arena.id, "wins"));
    }
    @Test void disabledAndIncompleteArenasRejectPlayers() {
        Player p = player(); arena.enabled = false; engine.join(p, arena, false); assertNull(engine.session(p));
        arena.enabled = true; arena.start = null; engine.join(p, arena, false); assertNull(engine.session(p));
    }
    @Test void editorAndEnableNameEveryConflictingArena() {
        arena.enabled = false;
        for (String id : List.of("north", "south")) {
            Arena existing = new Arena(id, Arena.Mode.SOLO); existing.enabled = true;
            int x = id.equals("north") ? 0 : 20;
            existing.corner1 = new Location(world, x, 70, 20); existing.corner2 = new Location(world, x, 60, 0);
            existing.start = existing.corner1; store.arenas.put(id, existing);
        }
        Player p = player(); plugin.commands = new GameCommands(plugin);
        Menus menus = spy(new Menus(plugin));
        doNothing().when(menus).show(eq(p), anyString(), anyString(), anyList());
        menus.edit(p, arena);
        verify(menus).show(eq(p), anyString(), argThat(text ->
            text.contains("north") && text.contains("south") && !text.contains("Setup complete")), anyList());
        var failure = assertThrows(IllegalArgumentException.class, () -> plugin.commands.admin(p, new String[]{"enable", arena.id}));
        assertTrue(failure.getMessage().contains("north")); assertTrue(failure.getMessage().contains("south"));
        assertFalse(store.arenas.get(arena.id).enabled);
    }
    @Test void setupIgnoresSelfDisabledAndDisjointArenas() throws Exception {
        Arena other = new Arena("other", Arena.Mode.SOLO);
        other.corner1 = arena.corner1; other.corner2 = arena.corner2;
        store.arenas.put(other.id, other); GameCommands commands = new GameCommands(plugin); Player p = player();
        commands.admin(p, new String[]{"enable", arena.id});
        other.enabled = true;
        World elsewhere = mock(World.class); when(elsewhere.getName()).thenReturn("elsewhere");
        other.corner1 = new Location(elsewhere, 0, 0, 0); other.corner2 = new Location(elsewhere, 20, 100, 20);
        other.start = other.corner1;
        commands.admin(p, new String[]{"enable", arena.id});
        other.corner1 = new Location(world, 0, 101, 0); other.corner2 = new Location(world, 20, 110, 20);
        other.start = other.corner1;
        commands.admin(p, new String[]{"enable", arena.id});
        assertTrue(arena.enabled);
        when(p.getLocation()).thenReturn(new Location(world, 20, 101, 20));
        var error = assertThrows(IllegalArgumentException.class, () -> commands.admin(p, new String[]{"set", arena.id, "corner2"}));
        assertTrue(error.getMessage().contains(other.id));
        assertEquals(100, store.arenas.get(arena.id).corner2.getBlockY());
    }
    @Test void soloRestartClearsCheckpointAndTimer() throws Exception {
        Player p = player(); arena.checkpoints.put("one", new Location(world, 3, 65, 3));
        engine.join(p, arena, false); engine.checkpoint(p, "one"); engine.session(p).previousElapsed = 99999;
        new GameCommands(plugin).restart(p);
        assertNull(engine.session(p).checkpoint); assertNull(store.checkpoint(p.getUniqueId(), arena.id)); assertTrue(engine.session(p).elapsed() < 1000);
    }
    @Test void deletedSavedCheckpointDoesNotKeepExpiredTimer() throws Exception {
        Player p = player(); store.checkpoint(p.getUniqueId(), arena.id, "deleted", 99999999);
        engine.join(p, arena, false); assertNull(engine.session(p).checkpoint); assertTrue(engine.session(p).elapsed() < 1000);
    }
    @Test void killTargetEndsMatchAndRestoresEveryone() {
        arena.mode = Arena.Mode.KILLS; arena.minPlayers = 2; arena.lobby = arena.start; arena.target = 1;
        Player a = player(), b = player(); engine.join(a, arena, false); engine.join(b, arena, false); engine.start(engine.match(arena));
        engine.died(b, a);
        assertNull(engine.session(a)); assertNull(engine.session(b)); assertFalse(engine.matches.containsKey(arena.id));
        assertEquals(1, store.stat(a.getUniqueId(), arena.id, "kills")); assertEquals(1, store.stat(a.getUniqueId(), arena.id, "wins"));
    }
    @Test void failedRewardsDoNotStrandOtherParticipantsOrSkipLaterCommands() {
        arena.mode = Arena.Mode.KILLS; arena.minPlayers = 2; arena.lobby = arena.start; arena.target = 1;
        arena.rewards.addAll(List.of("broken {player}", "missing {uuid}", "announce {arena}"));
        Player winner = player(), opponent = player(), spectator = player();
        engine.join(winner, arena, false); engine.join(opponent, arena, false); engine.join(spectator, arena, true);
        engine.start(engine.match(arena));
        var console = mock(org.bukkit.command.ConsoleCommandSender.class);
        bukkit.when(Bukkit::getConsoleSender).thenReturn(console);
        bukkit.when(() -> Bukkit.dispatchCommand(console, "broken Player")).thenAnswer(call -> {
            assertFalse(engine.pending(winner));
            assertEquals(1, store.stat(winner.getUniqueId(), arena.id, "wins"));
            throw new org.bukkit.command.CommandException("reward plugin failed");
        });
        bukkit.when(() -> Bukkit.dispatchCommand(console, "announce parkour")).thenReturn(true);

        engine.died(opponent, winner);

        bukkit.verify(() -> Bukkit.dispatchCommand(console, "broken Player"));
        bukkit.verify(() -> Bukkit.dispatchCommand(console, "missing " + winner.getUniqueId()));
        bukkit.verify(() -> Bukkit.dispatchCommand(console, "announce parkour"));
        assertTrue(engine.matches.isEmpty());
        for (Player p : List.of(winner, opponent, spectator)) {
            assertFalse(engine.pending(p));
            verify(p).saveData();
        }
    }
    @Test void infectionTurnsLastSurvivorAndResolvesMatch() {
        arena.mode = Arena.Mode.INFECTION; arena.teams = true; arena.minPlayers = 2; arena.lobby = arena.start;
        arena.redSpawn = arena.start; arena.blueSpawn = new Location(world, 2, 65, 2);
        Player a = player(), b = player(); engine.join(a, arena, false); engine.join(b, arena, false); engine.start(engine.match(arena));
        assertEquals("red", engine.session(a).team); assertEquals("blue", engine.session(b).team);
        engine.died(b, a); assertFalse(engine.matches.containsKey(arena.id)); assertNull(engine.session(a));
    }
    @Test void lastInfectedLeavingEndsUnlimitedMatchForSurvivors() {
        arena.mode = Arena.Mode.INFECTION; arena.teams = true; arena.minPlayers = 2; arena.lobby = arena.start;
        arena.redSpawn = arena.start; arena.blueSpawn = new Location(world, 2, 65, 2); arena.duration = 0;
        Player infected = player(), survivor = player(), observer = player();
        engine.join(infected, arena, false); engine.join(survivor, arena, false); engine.join(observer, arena, true);
        engine.start(engine.match(arena));
        engine.disconnect(infected); engine.tick();
        assertTrue(engine.matches.isEmpty());
        assertEquals(1, store.stat(survivor.getUniqueId(), arena.id, "wins"));
        assertEquals(0, store.stat(infected.getUniqueId(), arena.id, "wins"));
        assertEquals(0, store.stat(observer.getUniqueId(), arena.id, "wins"));
    }
    @Test void blockedInfectionStartDoesNotAwardAForfeit() {
        arena.mode = Arena.Mode.INFECTION; arena.teams = true; arena.minPlayers = 2; arena.lobby = arena.start;
        arena.redSpawn = new Location(world, 4, 65, 2); arena.blueSpawn = new Location(world, 2, 65, 2);
        Player infected = player(), survivor = player();
        engine.join(infected, arena, false); engine.join(survivor, arena, false);
        when(infected.teleport(arena.redSpawn, TeleportCause.PLUGIN)).thenReturn(false);
        engine.start(engine.match(arena)); engine.tick();
        assertTrue(engine.matches.isEmpty());
        assertEquals(0, store.stat(survivor.getUniqueId(), arena.id, "wins"));
    }
    @Test void departingJuggernautPassesRoleAndBuffToParticipantOnce() {
        arena.mode = Arena.Mode.JUGGERNAUT; arena.minPlayers = 2; arena.lobby = arena.start; arena.duration = 0;
        Player boss = player(), observer = player(), next = player(), other = player();
        for (Player p : List.of(boss, observer, next, other)) engine.join(p, arena, p == observer);
        Match match = engine.match(arena); engine.start(match);
        assertEquals(boss.getUniqueId(), match.juggernaut);
        engine.disconnect(boss); engine.tick(); engine.tick();
        assertEquals(next.getUniqueId(), match.juggernaut);
        verify(next).addPotionEffect(argThat(effect -> effect.getType().equals(org.bukkit.potion.PotionEffectType.RESISTANCE) && effect.isInfinite()));
        verify(observer, never()).addPotionEffect(any());
        engine.died(other, next);
        assertEquals(1, engine.session(next).score);
        engine.died(next, other);
        assertEquals(other.getUniqueId(), match.juggernaut);
    }
    @Test void blockedStartDoesNotGiveJuggernautBuffToRestoredPlayer() {
        arena.mode = Arena.Mode.JUGGERNAUT; arena.minPlayers = 2; arena.lobby = new Location(world, 3, 65, 2);
        Player blocked = player(), next = player(), other = player();
        for (Player p : List.of(blocked, next, other)) engine.join(p, arena, false);
        when(blocked.teleport(arena.start, TeleportCause.PLUGIN)).thenReturn(false);
        Match match = engine.match(arena); engine.start(match);
        assertFalse(engine.pending(blocked));
        verify(blocked, never()).addPotionEffect(any());
        assertEquals(next.getUniqueId(), match.juggernaut);
    }
    @Test void teamKillsDoNotScore() {
        arena.mode = Arena.Mode.KILLS; arena.teams = true; arena.minPlayers = 2; arena.lobby = arena.start;
        arena.redSpawn = arena.start; arena.blueSpawn = arena.start;
        Player a = player(), b = player(); engine.join(a, arena, false); engine.join(b, arena, false); engine.start(engine.match(arena));
        engine.session(b).team = engine.session(a).team;
        engine.died(b, a); assertEquals(0, engine.session(a).score);
    }
    @Test void duplicateTreasureSetupIsRejectedWithoutChangingTargets() throws Exception {
        arena.mode = Arena.Mode.TREASURE;
        Player admin = player();
        var block = mock(org.bukkit.block.Block.class);
        when(admin.getTargetBlockExact(6)).thenReturn(block);
        when(block.getLocation()).thenReturn(new Location(world, 1, 65, 1));
        GameCommands commands = new GameCommands(plugin);
        String[] add = {"set", arena.id, "treasure"};
        commands.admin(admin, add);
        String original = Files.readString(dir.resolve("arenas.yml"));
        assertThrows(IllegalArgumentException.class, () -> commands.admin(admin, add));
        assertEquals(1, store.arenas.get(arena.id).treasures.size());
        assertEquals(original, Files.readString(dir.resolve("arenas.yml")));
    }
    @Test void duplicateSavedTreasuresCannotCompleteAHuntWithOneClick() throws Exception {
        arena.mode = Arena.Mode.TREASURE; arena.target = 2;
        Location other = new Location(world, 3, 65, 2);
        arena.treasures.addAll(List.of(arena.start, new Location(world, 1, 65, 1, 90, 10), other));
        store.saveArenas();
        Store loaded = new Store(plugin); loaded.load();
        Arena hunt = loaded.arenas.get(arena.id);
        assertEquals(List.of(arena.start, other), hunt.treasures);
        Player p = player(); engine.join(p, hunt, false);
        var block = mock(org.bukkit.block.Block.class);
        var chest = mock(org.bukkit.block.Chest.class);
        when(block.getType()).thenReturn(Material.CHEST); when(block.getState()).thenReturn(chest);
        var event = mock(org.bukkit.event.player.PlayerInteractEvent.class);
        when(event.getPlayer()).thenReturn(p); when(event.getClickedBlock()).thenReturn(block);
        when(event.getAction()).thenReturn(org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK);
        when(event.getHand()).thenReturn(org.bukkit.inventory.EquipmentSlot.HAND);
        GameListener listener = new GameListener(plugin);
        when(block.getLocation()).thenReturn(arena.start);
        listener.interact(event); listener.interact(event);
        assertEquals(Set.of(0), engine.session(p).treasures);
        when(block.getLocation()).thenReturn(other);
        listener.interact(event);
        assertNull(engine.session(p));
        assertEquals(1, store.stat(p.getUniqueId(), hunt.id, "wins"));
    }
    @Test void arenaPermissionIsCheckedBeforeSnapshotCreation() {
        Player p = player(); arena.requirePermission = true; when(p.hasPermission("lumigames.arena.parkour")).thenReturn(false);
        engine.join(p, arena, false); assertNull(engine.session(p)); assertFalse(engine.recovery(p.getUniqueId()).exists());
    }
    org.bukkit.block.Sign gameSign(String action, String value) {
        var sign = mock(org.mockbukkit.mockbukkit.block.state.SignStateMock.class);
        when(sign.line(1)).thenReturn(net.kyori.adventure.text.Component.text(action));
        when(sign.line(2)).thenReturn(net.kyori.adventure.text.Component.text(arena.id));
        when(sign.line(3)).thenReturn(net.kyori.adventure.text.Component.text(value));
        return sign;
    }
    @Test void invalidTeamSignReportsAnErrorAndKeepsThePlayersTeam() {
        plugin.commands = new GameCommands(plugin);
        arena.mode = Arena.Mode.KILLS; arena.minPlayers = 2; arena.lobby = arena.start;
        arena.teams = true; arena.redSpawn = arena.start; arena.blueSpawn = arena.start;
        Player p = player(); engine.join(p, arena, false); String team = engine.session(p).team;
        GameListener listener = new GameListener(plugin);
        listener.useSign(p, gameSign("team", "green"));
        verify(plugin).error(p, "Choose red or blue.");
        assertEquals(team, engine.session(p).team);
    }
    @Test void loadoutSignOnlyRefreshesEligibleLobbyPlayers() {
        plugin.commands = new GameCommands(plugin);
        arena.mode = Arena.Mode.KILLS; arena.minPlayers = 2; arena.lobby = arena.start;
        Player p = player(), spectator = player(); engine.join(p, arena, false); engine.join(spectator, arena, true);
        var sign = gameSign("loadout", ""); GameListener listener = new GameListener(plugin);
        clearInvocations(p.getInventory(), spectator.getInventory());
        listener.useSign(p, sign); listener.useSign(spectator, sign);
        verify(p.getInventory()).clear(); verify(spectator.getInventory(), never()).clear();
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(false);
        engine.leave(p); clearInvocations(p.getInventory());
        assertTrue(engine.session(p).restoring);
        listener.useSign(p, sign); verify(p.getInventory(), never()).clear();
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(true);
        listener.useSign(p, gameSign("leave", "")); assertFalse(engine.pending(p));
    }
    @Test void revokedPlayPermissionStopsSignActionsButAllowsLeaving() {
        plugin.commands = new GameCommands(plugin);
        Player p = player(); engine.join(p, arena, false);
        when(p.hasPermission("lumigames.play")).thenReturn(false);
        GameListener listener = new GameListener(plugin); listener.useSign(p, gameSign("finish", ""));
        assertNotNull(engine.session(p)); assertEquals(0, store.stat(p.getUniqueId(), arena.id, "wins"));
        listener.useSign(p, gameSign("quit", "")); assertFalse(engine.pending(p));
    }
    @Test void invalidSnapshotIsKeptInsteadOfRestoringAnEmptyInventory() throws Exception {
        Player p = player(); var yaml = new YamlConfiguration(); yaml.createSection("snapshot").set("location", p.getLocation());
        DataFiles.save(yaml, engine.recovery(p.getUniqueId()));
        engine.recover(p); assertTrue(engine.recovery(p.getUniqueId()).exists()); verify(p.getInventory(), never()).setContents(any());
    }

    @Test void customScoringCountsDistinctSignsEvenWhenLocationHashesMatch() {
        arena.mode = Arena.Mode.CUSTOM; arena.minPlayers = 2; arena.lobby = arena.start;
        arena.corner1 = new Location(world, -10, 0, -10);
        Player a = player(), b = player(); engine.join(a, arena, false); engine.join(b, arena, false);
        engine.start(engine.match(arena));
        var sign = mock(org.mockbukkit.mockbukkit.block.state.SignStateMock.class);
        when(sign.line(1)).thenReturn(net.kyori.adventure.text.Component.text("score"));
        when(sign.line(2)).thenReturn(net.kyori.adventure.text.Component.text(arena.id));
        Location first = new Location(world, 1, 65, 1), second = new Location(world, -1, 65, -1);
        // These different blocks have the same Location.hashCode() in Paper 1.21.10.
        GameListener listener = new GameListener(plugin);
        when(sign.getLocation()).thenReturn(first); listener.useSign(a, sign);
        when(sign.getLocation()).thenReturn(first.clone()); listener.useSign(a, sign);
        assertEquals(1, engine.session(a).score);
        when(sign.getLocation()).thenReturn(second); listener.useSign(a, sign); listener.useSign(b, sign);
        assertEquals(2, engine.session(a).score); assertEquals(1, engine.session(b).score);
        engine.end(engine.match(arena), Set.of());
        engine.join(a, arena, false); engine.join(b, arena, false); engine.start(engine.match(arena));
        listener.useSign(a, sign); assertEquals(1, engine.session(a).score);
    }
    @Test void ctfRequiresOwnFlagAtHomeAndScoresDelivery() {
        arena.mode = Arena.Mode.CTF; arena.teams = true; arena.minPlayers = 2; arena.lobby = arena.start; arena.target = 2;
        arena.redSpawn = arena.start; arena.blueSpawn = new Location(world, 15, 65, 15);
        arena.redFlag = arena.redSpawn; arena.blueFlag = arena.blueSpawn;
        Player a = player(), b = player(); engine.join(a, arena, false); engine.join(b, arena, false); engine.start(engine.match(arena));
        GameListener listener = new GameListener(plugin);
        listener.flag(a, engine.session(a), arena.blueFlag); assertTrue(engine.session(a).carryingFlag);
        listener.flag(b, engine.session(b), arena.redFlag); assertTrue(engine.session(b).carryingFlag);
        listener.flag(a, engine.session(a), arena.redFlag); assertEquals(0, engine.session(a).score);
        engine.session(b).carryingFlag = false;
        listener.flag(a, engine.session(a), arena.redFlag); assertEquals(1, engine.session(a).score); assertFalse(engine.session(a).carryingFlag);
    }
    @Test void externalTeleportIsCancelledAndSchedulesLeave() {
        Player p = player(); engine.join(p, arena, false);
        var event = mock(org.bukkit.event.player.PlayerTeleportEvent.class); when(event.getPlayer()).thenReturn(p);
        new GameListener(plugin).teleport(event); verify(event).setCancelled(true); verify(plugin).sync(any(Runnable.class));
    }
    @Test void deferredTeleportsAndRespawnCannotAffectAReplacementSession() {
        Player p = player(); engine.join(p, arena, false);
        List<Runnable> tasks = new ArrayList<>();
        doAnswer(call -> { tasks.add(call.getArgument(0)); return null; }).when(plugin).sync(any());
        GameListener listener = new GameListener(plugin);
        var teleport = mock(org.bukkit.event.player.PlayerTeleportEvent.class); when(teleport.getPlayer()).thenReturn(p);
        var portal = mock(org.bukkit.event.player.PlayerPortalEvent.class); when(portal.getPlayer()).thenReturn(p);
        var respawn = mock(org.bukkit.event.player.PlayerRespawnEvent.class); when(respawn.getPlayer()).thenReturn(p);
        listener.respawn(respawn); listener.teleport(teleport); listener.portal(portal);
        verify(teleport).setCancelled(true); verify(portal).setCancelled(true);
        assertEquals(3, tasks.size());
        engine.leave(p); engine.join(p, arena, false);
        Session replacement = engine.session(p);
        clearInvocations(p, p.getInventory());
        tasks.forEach(Runnable::run);
        assertSame(replacement, engine.session(p));
        verify(p.getInventory(), never()).clear();
        verify(p, never()).saveData();
    }
    @Test void deferredLeaveStillRestoresTheOriginalSession() {
        Player p = player(); engine.join(p, arena, false);
        var event = mock(org.bukkit.event.player.PlayerTeleportEvent.class); when(event.getPlayer()).thenReturn(p);
        new GameListener(plugin).teleport(event);
        var task = org.mockito.ArgumentCaptor.forClass(Runnable.class);
        verify(plugin).sync(task.capture());
        task.getValue().run();
        assertFalse(engine.pending(p));
        verify(p).saveData();
    }
    @Test void scheduledLoginRecoveryDoesNotRestoreAnOldConnection() {
        Player p = player(); engine.join(p, arena, false);
        plugin.engine = new GameEngine(plugin, store);
        var event = mock(org.bukkit.event.player.PlayerJoinEvent.class); when(event.getPlayer()).thenReturn(p);
        new GameListener(plugin).join(event);
        var task = org.mockito.ArgumentCaptor.forClass(Runnable.class);
        verify(plugin).sync(task.capture());
        Player replacement = mock(Player.class);
        UUID id = p.getUniqueId();
        bukkit.when(() -> Bukkit.getPlayer(id)).thenReturn(replacement);
        task.getValue().run();
        verify(p, never()).saveData();
        assertTrue(engine.recovery(id).exists());
    }
    @Test void gameCommandsCannotEscapeThroughOtherPlugins() {
        Player p = player(); engine.join(p, arena, false);
        var event = mock(org.bukkit.event.player.PlayerCommandPreprocessEvent.class); when(event.getPlayer()).thenReturn(p); when(event.getMessage()).thenReturn("/minecraft:give Player diamond 64");
        new GameListener(plugin).command(event); verify(event).setCancelled(true);
        clearInvocations(event); when(event.getMessage()).thenReturn("/lg leave");
        new GameListener(plugin).command(event); verify(event, never()).setCancelled(true);
    }
    @Test void damageFromOutsideCannotAffectParticipants() {
        Player p = player(), outsider = player(); engine.join(p, arena, false);
        var event = mock(org.bukkit.event.entity.EntityDamageByEntityEvent.class); when(event.getEntity()).thenReturn(p); when(event.getDamager()).thenReturn(outsider);
        new GameListener(plugin).damage(event); verify(event).setCancelled(true);
    }
    org.bukkit.entity.Snowball launchSnowball(Player p) {
        var ball = mock(org.bukkit.entity.Snowball.class); when(ball.getShooter()).thenReturn(p);
        when(ball.getPersistentDataContainer()).thenReturn(new org.mockbukkit.mockbukkit.persistence.PersistentDataContainerMock());
        var launch = mock(org.bukkit.event.entity.ProjectileLaunchEvent.class); when(launch.getEntity()).thenReturn(ball);
        new GameListener(plugin).projectile(launch);
        return ball;
    }
    org.bukkit.event.entity.EntityDamageByEntityEvent hit(org.bukkit.entity.Entity shot, org.bukkit.entity.Entity target) {
        var event = mock(org.bukkit.event.entity.EntityDamageByEntityEvent.class);
        when(event.getDamager()).thenReturn(shot); when(event.getEntity()).thenReturn(target);
        GameListener listener = new GameListener(plugin);
        listener.damage(event); listener.entityDamage(event); return event;
    }
    @Test void onlyShotsLaunchedDuringTheCurrentGameCanScorePaintballHits() {
        Player shooter = player(), victim = player();
        arena.mode = Arena.Mode.KILLS; arena.minPlayers = 2; arena.lobby = arena.start; arena.pvp = true; arena.paintball = true;
        var outside = launchSnowball(shooter);
        engine.join(shooter, arena, false); engine.join(victim, arena, false); engine.start(engine.match(arena));
        var current = launchSnowball(shooter);
        var valid = hit(current, victim);
        verify(valid, never()).setCancelled(true); verify(valid).setDamage(1000);
        verify(hit(outside, victim)).setCancelled(true);
        engine.end(engine.match(arena), Set.of());
        engine.join(shooter, arena, false); engine.join(victim, arena, false); engine.start(engine.match(arena));
        verify(hit(current, victim)).setCancelled(true);
        verify(hit(launchSnowball(shooter), victim)).setDamage(1000);
    }
    @Test void projectilesCannotAffectReplacementSessionsInTheSameMatch() {
        arena.pvp = true;
        Player shooter = player(), victim = player();
        engine.join(shooter, arena, false); engine.join(victim, arena, false);
        var old = launchSnowball(shooter);
        engine.leave(shooter); engine.join(shooter, arena, false);
        verify(hit(old, victim)).setCancelled(true);
        verify(hit(launchSnowball(shooter), victim), never()).setCancelled(true);
    }
    @Test void gameProjectilesStayIsolatedAfterTheirShooterLeaves() {
        Player shooter = player(), outsider = player();
        var animal = mock(org.bukkit.entity.Cow.class); when(animal.getLocation()).thenReturn(new Location(world, 50, 70, 50));
        var normal = launchSnowball(shooter);
        verify(hit(normal, outsider), never()).setCancelled(true);
        verify(hit(normal, animal), never()).setCancelled(true);
        engine.join(shooter, arena, false); var shot = launchSnowball(shooter); engine.leave(shooter);
        verify(hit(shot, outsider)).setCancelled(true);
        verify(hit(shot, animal)).setCancelled(true);
    }
    @Test void participantsCannotDamageOutsiders() {
        Player p = player(), outsider = player(); engine.join(p, arena, false);
        var event = mock(org.bukkit.event.entity.EntityDamageByEntityEvent.class); when(event.getEntity()).thenReturn(outsider); when(event.getDamager()).thenReturn(p);
        new GameListener(plugin).damage(event); verify(event).setCancelled(true);
    }
    boolean canPickUpArrow(Player p, org.bukkit.entity.AbstractArrow arrow) {
        var event = new org.bukkit.event.player.PlayerPickupArrowEvent(p, mock(org.bukkit.entity.Item.class), arrow);
        new GameListener(plugin).pickupArrow(event);
        return !event.isCancelled();
    }
    @Test void arrowsFromOrdinaryKitsCannotEscapeAfterTheShooterLeaves() {
        Player shooter = player(), outsider = player(); engine.join(shooter, arena, false);
        var arrow = mock(org.bukkit.entity.Arrow.class); when(arrow.getShooter()).thenReturn(shooter);
        when(arrow.getPersistentDataContainer()).thenReturn(new org.mockbukkit.mockbukkit.persistence.PersistentDataContainerMock());
        var launch = mock(org.bukkit.event.entity.ProjectileLaunchEvent.class); when(launch.getEntity()).thenReturn(arrow);
        new GameListener(plugin).projectile(launch);
        assertFalse(canPickUpArrow(outsider, arrow));
        engine.leave(shooter);
        assertFalse(canPickUpArrow(shooter, arrow)); assertFalse(canPickUpArrow(outsider, arrow));
    }
    @Test void outsideArrowsAreCollectibleOnlyOutsidePlayAndRecovery() {
        Player p = player();
        var arrow = mock(org.bukkit.entity.Arrow.class);
        when(arrow.getPersistentDataContainer()).thenReturn(new org.mockbukkit.mockbukkit.persistence.PersistentDataContainerMock());
        assertTrue(canPickUpArrow(p, arrow));
        engine.join(p, arena, false);
        assertFalse(canPickUpArrow(p, arrow));
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(false, true);
        engine.disconnect(p); assertNull(engine.session(p));
        assertFalse(canPickUpArrow(p, arrow));
        engine.recover(p); assertTrue(canPickUpArrow(p, arrow));
    }
    @Test void spectatorsAreProtectedFromDamage() {
        arena.mode = Arena.Mode.KILLS; arena.minPlayers = 2; arena.lobby = arena.start;
        Player p = player(); engine.join(p, arena, true);
        var event = mock(org.bukkit.event.entity.EntityDamageEvent.class); when(event.getEntity()).thenReturn(p);
        new GameListener(plugin).damage(event); verify(event).setCancelled(true);
    }
    @Test void physicalEventsProtectFarmlandWithoutAHand() {
        Player p = player();
        var block = mock(org.bukkit.block.Block.class);
        when(block.getType()).thenReturn(Material.FARMLAND);
        when(block.getLocation()).thenReturn(arena.start);
        var event = mock(org.bukkit.event.player.PlayerInteractEvent.class);
        when(event.getAction()).thenReturn(org.bukkit.event.block.Action.PHYSICAL);
        when(event.getPlayer()).thenReturn(p); when(event.getClickedBlock()).thenReturn(block);
        new GameListener(plugin).interact(event);
        verify(event).setCancelled(true);
    }
    @Test void bothHandsProtectContainersButOnlyMainHandFindsTreasure() {
        Player p = player(); arena.mode = Arena.Mode.TREASURE;
        arena.treasures.add(arena.start); arena.treasures.add(new Location(world, 3, 65, 4));
        engine.join(p, arena, false);
        var block = mock(org.bukkit.block.Block.class);
        when(block.getType()).thenReturn(Material.CHEST); when(block.getLocation()).thenReturn(arena.start);
        var state = mock(org.bukkit.block.Chest.class); when(block.getState()).thenReturn(state);
        var event = mock(org.bukkit.event.player.PlayerInteractEvent.class);
        when(event.getAction()).thenReturn(org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK);
        when(event.getPlayer()).thenReturn(p); when(event.getClickedBlock()).thenReturn(block);
        GameListener listener = new GameListener(plugin);
        when(event.getHand()).thenReturn(org.bukkit.inventory.EquipmentSlot.OFF_HAND);
        listener.interact(event);
        verify(event).setCancelled(true);
        assertTrue(engine.session(p).treasures.isEmpty());
        when(event.getHand()).thenReturn(org.bukkit.inventory.EquipmentSlot.HAND);
        when(event.useInteractedBlock()).thenReturn(org.bukkit.event.Event.Result.DENY);
        listener.interact(event);
        assertTrue(engine.session(p).treasures.isEmpty());
        when(event.useInteractedBlock()).thenReturn(org.bukkit.event.Event.Result.ALLOW);
        listener.interact(event);
        assertEquals(Set.of(0), engine.session(p).treasures);
    }
    @Test void arenaEggsCannotSpawnChickensAfterThePlayerLeaves() {
        var egg = mock(org.bukkit.entity.Egg.class);
        when(egg.getPersistentDataContainer()).thenReturn(new org.mockbukkit.mockbukkit.persistence.PersistentDataContainerMock());
        var hatch = mock(com.destroystokyo.paper.event.entity.ThrownEggHatchEvent.class);
        when(hatch.getEgg()).thenReturn(egg);
        GameListener listener = new GameListener(plugin);
        listener.eggHatch(hatch); verify(hatch, never()).setHatching(false);
        Player p = player(); arena.paintball = true; engine.join(p, arena, false);
        when(egg.getShooter()).thenReturn(p);
        var launch = mock(org.bukkit.event.entity.ProjectileLaunchEvent.class);
        when(launch.getEntity()).thenReturn(egg); listener.projectile(launch);
        engine.leave(p);
        listener.eggHatch(hatch); verify(hatch).setHatching(false);
    }
    @Test void restrictItemsInEitherHandAndAllowPaintballProjectiles() {
        Player p = player(); arena.paintball = true; engine.join(p, arena, false);
        var item = mock(org.bukkit.inventory.ItemStack.class);
        var event = mock(org.bukkit.event.player.PlayerInteractEvent.class);
        when(event.getPlayer()).thenReturn(p); when(event.getItem()).thenReturn(item);
        when(event.getAction()).thenReturn(org.bukkit.event.block.Action.RIGHT_CLICK_AIR);
        when(event.useInteractedBlock()).thenReturn(org.bukkit.event.Event.Result.DENY);
        GameListener listener = new GameListener(plugin);
        Material nonFoodTool = mock(Material.class);
        for (var hand : List.of(org.bukkit.inventory.EquipmentSlot.HAND, org.bukkit.inventory.EquipmentSlot.OFF_HAND)) {
            when(event.getHand()).thenReturn(hand);
            when(item.getType()).thenReturn(nonFoodTool);
            listener.interact(event);
            verify(event).setUseItemInHand(org.bukkit.event.Event.Result.DENY);
            clearInvocations(event);
            for (Material projectile : List.of(Material.SNOWBALL, Material.EGG)) {
                when(item.getType()).thenReturn(projectile);
                listener.interact(event);
                verify(event, never()).setUseItemInHand(org.bukkit.event.Event.Result.DENY);
            }
        }
    }
    @Test void checkpointWriteFailureDoesNotAdvanceInMemoryProgress() throws Exception {
        Player p = player(); arena.checkpoints.put("one", new Location(world, 3, 65, 3)); engine.join(p, arena, false);
        Files.createDirectory(dir.resolve("progress.yml"));
        engine.checkpoint(p, "one"); assertNull(engine.session(p).checkpoint); assertNull(store.checkpoint(p.getUniqueId(), arena.id));
    }

    Location[] linkedPlates() {
        Location first = new Location(world, 3.5, 65.1, 3.5), second = new Location(world, 6.5, 65.1, 3.5);
        arena.checkpoints.put("one", first); arena.checkpointPlates.put("one", new ArrayList<>(List.of(first, second)));
        return new Location[]{first, second};
    }
    @Test void alternatePlatesChangeSpawnWithoutAdvancingCheckpoint() {
        Location[] plates = linkedPlates(); Player p = player(); engine.join(p, arena, false);
        engine.checkpoint(p, "one", plates[0]); assertEquals(plates[0], engine.spawn(engine.session(p)));
        engine.checkpoint(p, "one", plates[1]); assertEquals("one", engine.session(p).checkpoint); assertEquals(plates[1], engine.spawn(engine.session(p)));
        engine.revert(p); verify(p).teleport(plates[1], TeleportCause.PLUGIN);
        engine.checkpoint(p, "one", plates[0]); assertEquals(plates[0], engine.spawn(engine.session(p)));
    }
    @Test void selectedPlatePersistsAcrossLeaveReloadAndRejoin() throws Exception {
        Location[] plates = linkedPlates(); Player p = player(); engine.join(p, arena, false); engine.checkpoint(p, "one", plates[1]); engine.leave(p);
        Store loaded = new Store(plugin); loaded.load(); assertEquals(plates[1], loaded.checkpointSpawn(p.getUniqueId(), arena.id));
        GameEngine restarted = new GameEngine(plugin, loaded); loaded.arenas.put(arena.id, arena);
        restarted.join(p, arena, false); assertEquals(plates[1], restarted.spawn(restarted.session(p)));
    }
    @Test void checkpointPlateCannotSkipForwardOrMoveBackToOlderStage() {
        Location[] plates = linkedPlates(); Location last = new Location(world, 9.5, 65.1, 3.5);
        arena.checkpoints.put("two", last); arena.checkpointPlates.put("two", List.of(last));
        Player p = player(); engine.join(p, arena, false);
        engine.checkpoint(p, "two", last); assertNull(engine.session(p).checkpoint);
        engine.checkpoint(p, "one", plates[1]); engine.checkpoint(p, "two", last); engine.checkpoint(p, "one", plates[0]);
        assertEquals("two", engine.session(p).checkpoint); assertEquals(last, engine.spawn(engine.session(p)));
    }
    @Test void removingSelectedPlateFallsBackToRemainingCheckpointSpawn() {
        Location[] plates = linkedPlates(); Player p = player(); engine.join(p, arena, false); engine.checkpoint(p, "one", plates[1]);
        arena.checkpointPlates.get("one").remove(plates[1]); assertEquals(plates[0], engine.spawn(engine.session(p)));
    }
    @Test void writeFailureDoesNotSwitchTheSelectedPlate() throws Exception {
        Location[] plates = linkedPlates(); Player p = player(); engine.join(p, arena, false); engine.checkpoint(p, "one", plates[0]);
        java.nio.file.Files.delete(dir.resolve("progress.yml")); java.nio.file.Files.createDirectory(dir.resolve("progress.yml"));
        engine.checkpoint(p, "one", plates[1]); assertEquals(plates[0], engine.spawn(engine.session(p))); assertEquals(plates[0], store.checkpointSpawn(p.getUniqueId(), arena.id));
    }
    @Test void restartAndWinClearSelectedPlate() throws Exception {
        Location[] plates = linkedPlates(); Player p = player(); engine.join(p, arena, false); engine.checkpoint(p, "one", plates[1]);
        new GameCommands(plugin).restart(p); assertNull(engine.session(p).checkpointSpawn); assertNull(store.checkpointSpawn(p.getUniqueId(), arena.id));
        engine.checkpoint(p, "one", plates[1]); engine.finish(p); assertNull(store.checkpointSpawn(p.getUniqueId(), arena.id));
    }
    @Test void physicalPressurePlateEventSupportsAnyLinkedPlateMaterial() {
        Location[] plates = linkedPlates(); Player p = player(); engine.join(p, arena, false);
        var block = mock(org.bukkit.block.Block.class); when(block.getType()).thenReturn(Material.STONE_PRESSURE_PLATE); when(block.getLocation()).thenReturn(plates[1]);
        var event = mock(org.bukkit.event.player.PlayerInteractEvent.class);
        when(event.getPlayer()).thenReturn(p); when(event.getAction()).thenReturn(org.bukkit.event.block.Action.PHYSICAL); when(event.getClickedBlock()).thenReturn(block);
        new GameListener(plugin).interact(event); assertEquals(plates[1], engine.spawn(engine.session(p)));
    }
    @Test void rejectedTreasureEditKeepsEnabledArenaPlayable() throws Exception {
        arena.mode = Arena.Mode.TREASURE;
        arena.treasures.add(arena.start);
        GameCommands commands = new GameCommands(plugin);
        Player admin = player();
        assertThrows(IllegalArgumentException.class, () -> commands.admin(admin, new String[]{"clear-treasures", arena.id}));
        Arena restored = store.arenas.get(arena.id);
        assertEquals(List.of(arena.start), restored.treasures);
        assertTrue(restored.problems().isEmpty());
        commands.admin(admin, new String[]{"option", arena.id, "name", "Hunt"});
        Store loaded = new Store(plugin); loaded.load();
        assertEquals(List.of(arena.start), loaded.arenas.get(arena.id).treasures);
    }
    @Test void failedArenaWritesKeepOriginalPlateOrderAndRewards() throws Exception {
        Location[] plates = linkedPlates();
        arena.rewards.add("give {player} diamond");
        Player admin = player();
        var block = mock(org.bukkit.block.Block.class);
        when(block.getType()).thenReturn(Material.STONE_PRESSURE_PLATE);
        when(block.getLocation()).thenReturn(plates[0]);
        when(admin.getTargetBlockExact(6)).thenReturn(block);
        GameCommands commands = new GameCommands(plugin);
        Files.createDirectory(dir.resolve("arenas.yml"));
        assertThrows(java.io.IOException.class, () -> commands.admin(admin, new String[]{"unlink-checkpoint", arena.id, "one"}));
        assertThrows(java.io.IOException.class, () -> commands.admin(admin, new String[]{"reward", arena.id, "clear"}));
        Arena restored = store.arenas.get(arena.id);
        assertEquals(List.of(plates), restored.checkpointPlates.get("one"));
        assertEquals(plates[0], restored.checkpoints.get("one"));
        assertEquals(List.of("give {player} diamond"), restored.rewards);
    }
    @Test void linkCommandsAddSeveralPlatesAndRejectCrossCheckpointLinks() throws Exception {
        Player admin = player(); var block = mock(org.bukkit.block.Block.class); when(block.getType()).thenReturn(Material.OAK_PRESSURE_PLATE);
        when(block.getLocation()).thenReturn(new Location(world, 3, 65, 3)); when(admin.getTargetBlockExact(6)).thenReturn(block);
        GameCommands commands = new GameCommands(plugin); commands.admin(admin, new String[]{"link-checkpoint", arena.id, "one"});
        assertEquals(1, arena.checkpointPlates.get("one").size()); assertEquals(new Location(world, 3.5, 65.1, 3.5), arena.checkpoints.get("one"));
        when(block.getLocation()).thenReturn(new Location(world, 6, 65, 3)); commands.admin(admin, new String[]{"link-checkpoint", arena.id, "one"});
        assertEquals(2, arena.checkpointPlates.get("one").size());
        assertThrows(IllegalArgumentException.class, () -> commands.admin(admin, new String[]{"link-checkpoint", arena.id, "two"}));
        assertEquals(1, store.arenas.get(arena.id).checkpoints.size());
    }
    @Test void unlinkLastPlateStopsActivationButPreservesSignCheckpoint() throws Exception {
        Player admin = player(); Location[] plates = linkedPlates(); arena.checkpointPlates.get("one").remove(plates[1]);
        var block = mock(org.bukkit.block.Block.class); when(block.getType()).thenReturn(Material.STONE_PRESSURE_PLATE); when(block.getLocation()).thenReturn(plates[0]); when(admin.getTargetBlockExact(6)).thenReturn(block);
        new GameCommands(plugin).admin(admin, new String[]{"unlink-checkpoint", arena.id, "one"});
        assertNull(arena.checkpointAt(plates[0])); assertTrue(arena.checkpoints.containsKey("one"));
        engine.join(admin, arena, false); engine.checkpoint(admin, "one"); assertEquals("one", engine.session(admin).checkpoint);
    }

    @Test void playersKeepIndependentPlateSelections() {
        Location[] plates = linkedPlates(); Player first = player(), second = player(); engine.join(first, arena, false); engine.join(second, arena, false);
        engine.checkpoint(first, "one", plates[0]); engine.checkpoint(second, "one", plates[1]);
        assertEquals(plates[0], engine.spawn(engine.session(first))); assertEquals(plates[1], engine.spawn(engine.session(second)));
    }
    @Test void combatMovementSkipsCourseBlocksAndConfiguration() {
        arena.mode = Arena.Mode.KILLS; arena.minPlayers = 2; arena.lobby = arena.start;
        Player a = player(), b = player(); engine.join(a, arena, false); engine.join(b, arena, false);
        engine.start(engine.match(arena));
        var feet = mock(org.bukkit.block.Block.class); when(feet.getType()).thenReturn(Material.HEAVY_WEIGHTED_PRESSURE_PLATE);
        when(world.getBlockAt(any(Location.class))).thenReturn(feet);
        var event = mock(org.bukkit.event.player.PlayerMoveEvent.class);
        when(event.getPlayer()).thenReturn(a); when(event.getFrom()).thenReturn(arena.start);
        when(event.getTo()).thenReturn(new Location(world, 4.5, 65, 3));
        GameListener listener = new GameListener(plugin);
        clearInvocations(plugin, world);
        for (int i = 0; i < 100; i++) listener.move(event);
        verify(world, never()).getBlockAt(any(Location.class));
        verify(plugin, never()).getConfig();
        verify(plugin, never()).error(eq(a), anyString());
    }
    @Test void movingToAFlagStillCapturesItWithoutCourseLookups() {
        arena.mode = Arena.Mode.CTF; arena.teams = true; arena.minPlayers = 2; arena.lobby = arena.start;
        arena.redFlag = arena.redSpawn = arena.start; arena.blueFlag = arena.blueSpawn = new Location(world, 14, 65, 3);
        Player a = player(), b = player(); engine.join(a, arena, false); engine.join(b, arena, false);
        engine.start(engine.match(arena));
        var event = mock(org.bukkit.event.player.PlayerMoveEvent.class);
        when(event.getPlayer()).thenReturn(a); when(event.getFrom()).thenReturn(arena.start); when(event.getTo()).thenReturn(arena.blueFlag);
        new GameListener(plugin).move(event);
        assertTrue(engine.session(a).carryingFlag);
        verify(world, never()).getBlockAt(any(Location.class));
    }
    @Test void courseMovementResolvesOnlyRelevantTriggersAndHonorsConfigChanges() {
        var config = spy(new YamlConfiguration()); when(plugin.getConfig()).thenReturn(config);
        Player p = player(); engine.join(p, arena, false);
        var block = mock(org.bukkit.block.Block.class); when(block.getType()).thenReturn(Material.STONE);
        when(world.getBlockAt(any(Location.class))).thenReturn(block);
        var event = mock(org.bukkit.event.player.PlayerMoveEvent.class);
        when(event.getPlayer()).thenReturn(p); when(event.getFrom()).thenReturn(arena.start);
        when(event.getTo()).thenReturn(new Location(world, 2, 65, 4));
        GameListener listener = new GameListener(plugin);
        listener.move(event); listener.move(event);
        verify(config, never()).getString(eq("checkpoint-material"), anyString());
        assertNotNull(engine.session(p));
        config.set("finish-material", "minecraft:stone");
        listener.move(event);
        assertEquals(1, store.stat(p.getUniqueId(), arena.id, "wins"));
    }
    @Test void linkedHeavyPlateIsCheckpointAndSeparateHeavyPlateFinishes() {
        Location[] plates = linkedPlates(); Player p = player(); engine.join(p, arena, false);
        var block = mock(org.bukkit.block.Block.class); when(block.getType()).thenReturn(Material.HEAVY_WEIGHTED_PRESSURE_PLATE);
        when(world.getBlockAt(any(Location.class))).thenReturn(block);
        var event = mock(org.bukkit.event.player.PlayerMoveEvent.class); when(event.getPlayer()).thenReturn(p);
        when(event.getFrom()).thenReturn(new Location(world, 3, 65, 2)); when(event.getTo()).thenReturn(plates[1]);
        GameListener listener = new GameListener(plugin); listener.move(event);
        assertNotNull(engine.session(p)); assertEquals(plates[1], engine.spawn(engine.session(p))); assertEquals(0, store.stat(p.getUniqueId(), arena.id, "wins"));
        when(event.getTo()).thenReturn(new Location(world, 10.5, 65.1, 10.5)); listener.move(event);
        assertNull(engine.session(p)); assertEquals(1, store.stat(p.getUniqueId(), arena.id, "wins"));
    }

    @Test void unlimitedSoloDoesNotExpireButStillFinishes() {
        arena.duration = 0; Player p = player(); engine.join(p, arena, false);
        engine.session(p).previousElapsed = 100000000; engine.tick(); assertNotNull(engine.session(p));
        engine.finish(p); assertNull(engine.session(p)); assertEquals(1, store.stat(p.getUniqueId(), arena.id, "wins"));
    }
    @Test void rewardCannotJoinAnArenaWhileItsOtherParticipantsAreLeaving() {
        arena.mode = Arena.Mode.KILLS; arena.minPlayers = 2; arena.lobby = arena.start;
        Player winner = player(), opponent = player(), newcomer = player();
        engine.join(winner, arena, false); engine.join(opponent, arena, false);
        Match match = engine.match(arena); engine.start(match);
        arena.rewards.add("queue");
        var console = mock(org.bukkit.command.ConsoleCommandSender.class);
        bukkit.when(Bukkit::getConsoleSender).thenReturn(console);
        bukkit.when(() -> Bukkit.dispatchCommand(console, "queue")).thenAnswer(call -> {
            engine.join(newcomer, arena, false);
            assertNull(engine.session(newcomer));
            assertFalse(engine.recovery(newcomer.getUniqueId()).exists());
            return true;
        });
        engine.end(match, Set.of(winner.getUniqueId()));
        bukkit.verify(() -> Bukkit.dispatchCommand(console, "queue"));
        assertTrue(engine.matches.isEmpty()); assertTrue(engine.sessions.isEmpty());
        engine.join(newcomer, arena, false);
        assertTrue(engine.matches.get(arena.id).players.contains(newcomer.getUniqueId()));
    }
    @Test void rewardMovingAnOpponentCannotMakeTheOldMatchEndTheirNewSession() {
        arena.mode = Arena.Mode.KILLS; arena.minPlayers = 2; arena.lobby = arena.start;
        Arena other = new Arena("other", Arena.Mode.SOLO); other.enabled = true;
        other.corner1 = new Location(world, 60, 0, 60); other.corner2 = new Location(world, 80, 100, 80);
        other.start = new Location(world, 70, 65, 70); store.arenas.put(other.id, other);
        Player winner = player(), opponent = player();
        engine.join(winner, arena, false); engine.join(opponent, arena, false);
        Match old = engine.match(arena); engine.start(old); arena.rewards.add("transfer");
        var console = mock(org.bukkit.command.ConsoleCommandSender.class);
        bukkit.when(Bukkit::getConsoleSender).thenReturn(console);
        bukkit.when(() -> Bukkit.dispatchCommand(console, "transfer")).thenAnswer(call -> {
            engine.leave(opponent); engine.join(opponent, other, false); return true;
        });
        engine.end(old, Set.of(winner.getUniqueId()));
        assertSame(other, engine.session(opponent).arena);
        assertTrue(engine.recovery(opponent.getUniqueId()).exists());
    }
    @Test void finishingTheOldMatchCannotRemoveAReplacementOrRollBackTwice() throws Exception {
        arena.mode = Arena.Mode.KILLS; arena.minPlayers = 2; arena.lobby = arena.start;
        Player first = player(), winner = player();
        engine.join(first, arena, false); engine.join(winner, arena, false);
        Match old = engine.match(arena); engine.start(old);
        BlockJournal journal = mock(BlockJournal.class);
        when(journal.restore()).thenReturn(true); engine.journals.put(arena.id, journal);
        arena.rewards.add("queue");
        var console = mock(org.bukkit.command.ConsoleCommandSender.class);
        bukkit.when(Bukkit::getConsoleSender).thenReturn(console);
        bukkit.when(() -> Bukkit.dispatchCommand(console, "queue")).thenAnswer(call -> {
            engine.join(winner, arena, false); return true;
        });
        engine.end(old, Set.of(winner.getUniqueId()));
        Match next = engine.matches.get(arena.id);
        assertNotNull(next); assertNotSame(old, next); assertNotNull(engine.session(winner));
        assertTrue(next.players.contains(winner.getUniqueId()));
        engine.end(old, Set.of());
        assertSame(next, engine.matches.get(arena.id)); verify(journal).restore();
    }
    @Test void unlimitedMultiplayerStillEndsOnWinningScore() {
        arena.mode = Arena.Mode.KILLS; arena.minPlayers = 2; arena.lobby = arena.start; arena.duration = 0; arena.target = 1;
        Player a = player(), b = player(); engine.join(a, arena, false); engine.join(b, arena, false); Match m = engine.match(arena); engine.start(m);
        engine.tick(); engine.tick(); assertEquals(Match.Phase.RUNNING, m.phase); assertEquals(0, m.remaining);
        engine.died(b, a); assertNull(engine.session(a)); assertEquals(1, store.stat(a.getUniqueId(), arena.id, "wins"));
    }
    @Test void timedOutCourseClearsCheckpointAndNextAttemptStartsFresh() throws Exception {
        Location[] plates = linkedPlates();
        arena.duration = 60;
        Player p = player(); engine.join(p, arena, false);
        engine.checkpoint(p, "one", plates[1]);
        engine.session(p).previousElapsed = 60000;
        engine.tick();
        assertNull(engine.session(p));
        Store loaded = new Store(plugin); loaded.load();
        assertNull(loaded.checkpoint(p.getUniqueId(), arena.id));
        assertNull(loaded.checkpointSpawn(p.getUniqueId(), arena.id));
        assertEquals(0, loaded.elapsed(p.getUniqueId(), arena.id));
        engine.join(p, arena, false);
        assertEquals(arena.start, engine.spawn(engine.session(p)));
        engine.tick();
        assertNotNull(engine.session(p));
    }
    @Test void expiredProgressFromOlderVersionsCannotTrapPlayersOnRejoin() throws Exception {
        Location[] plates = linkedPlates(); Player p = player();
        store.checkpoint(p.getUniqueId(), arena.id, "one", plates[1], arena.duration * 1000L);
        engine.join(p, arena, false);
        assertNull(engine.session(p).checkpoint);
        assertEquals(0, engine.session(p).previousElapsed);
        assertEquals(arena.start, engine.spawn(engine.session(p)));
        engine.leave(p);
        arena.duration = 0;
        engine.join(p, arena, false);
        assertNull(engine.session(p).checkpoint);
        Store reloaded = new Store(plugin); reloaded.load();
        assertNull(reloaded.checkpoint(p.getUniqueId(), arena.id));
        assertNull(reloaded.checkpointSpawn(p.getUniqueId(), arena.id));
        assertEquals(0, reloaded.elapsed(p.getUniqueId(), arena.id));
    }
    @Test void finishAfterDeadlineCannotWinBetweenTimerTicks() {
        Player p = player(); engine.join(p, arena, false);
        engine.session(p).previousElapsed = arena.duration * 1000L;
        engine.finish(p);
        assertNull(engine.session(p));
        assertEquals(0, store.stat(p.getUniqueId(), arena.id, "wins"));
        verify(plugin).message(p, "Time is up.");
    }
    @Test void positiveTimeLimitsStillExpire() {
        arena.duration = 1; Player p = player(); engine.join(p, arena, false); engine.session(p).previousElapsed = 2000;
        engine.tick(); assertNull(engine.session(p)); assertEquals(0, store.stat(p.getUniqueId(), arena.id, "wins"));
    }
    @Test void clearExitPersistsAndRestoresEachPlayersOriginalLocation() throws Exception {
        GameCommands commands = new GameCommands(plugin); Player admin = player();
        commands.admin(admin, new String[]{"set", arena.id, "exit"});
        assertEquals(admin.getLocation(), arena.exit);
        assertEquals(List.of("clear-exit"), commands.onTabComplete(admin, null, "lg", new String[]{"admin", "clear-e"}));
        commands.admin(admin, new String[]{"clear-exit", arena.id});
        Store loaded = new Store(plugin); loaded.load();
        Arena saved = loaded.arenas.get(arena.id);
        assertTrue(saved.enabled); assertNull(saved.exit);
        Player p = player(); Location original = new Location(world, 65.5, 70, 38, 120, -15);
        when(p.getLocation()).thenReturn(original);
        engine.join(p, saved, false); engine.leave(p);
        verify(p).teleport(original, TeleportCause.PLUGIN);
    }
    @Test void clearExitRequiresAnAdminAndAnInactiveArena() {
        GameCommands commands = new GameCommands(plugin); Player p = player();
        String[] clear = {"clear-exit", arena.id};
        Location exit = new Location(world, 60, 70, 80); arena.exit = exit;
        when(p.hasPermission("lumigames.admin")).thenReturn(false);
        assertThrows(IllegalArgumentException.class, () -> commands.admin(p, clear));
        when(p.hasPermission("lumigames.admin")).thenReturn(true);
        engine.join(p, arena, false);
        assertThrows(IllegalArgumentException.class, () -> commands.admin(p, clear));
        assertEquals(exit, arena.exit); assertEquals(exit, engine.session(p).returnLocation);
    }
    @Test void clearExitRollsBackWhenSavingFails() throws Exception {
        GameCommands commands = new GameCommands(plugin); Player admin = player();
        Location exit = new Location(world, 60, 70, 80); arena.exit = exit;
        Files.createDirectory(dir.resolve("arenas.yml"));
        assertThrows(java.io.IOException.class, () -> commands.admin(admin, new String[]{"clear-exit", arena.id}));
        assertEquals(exit, store.arenas.get(arena.id).exit);
    }
    @Test void exitControlOnlyAppearsForFixedExitsAndRequiresConfirmation() {
        Player p = player(); plugin.commands = new GameCommands(plugin);
        Menus menus = spy(new Menus(plugin)); Map<String, Runnable> actions = new HashMap<>();
        doAnswer(call -> {
            actions.clear();
            for (Menus.Button button : call.<List<Menus.Button>>getArgument(3)) actions.put(button.label(), button.action());
            return null;
        }).when(menus).show(eq(p), anyString(), anyString(), anyList());
        menus.positions(p, arena); assertFalse(actions.containsKey("Clear exit"));
        arena.exit = p.getLocation(); menus.positions(p, arena);
        actions.get("Clear exit").run(); actions.get("Cancel").run();
        verify(p, never()).performCommand(anyString());
        actions.get("Clear exit").run();
        arena.exit = new Location(world, 55, 70, 80);
        actions.get("Confirm").run();
        verify(p, never()).performCommand(anyString());
        menus.positions(p, arena); actions.get("Clear exit").run();
        Arena replacement = new Arena(arena.id, arena.mode); replacement.exit = arena.exit.clone();
        store.arenas.put(arena.id, replacement);
        actions.get("Confirm").run();
        verify(p, never()).performCommand(anyString());
        menus.positions(p, replacement); actions.get("Clear exit").run(); actions.get("Confirm").run();
        verify(p).performCommand("lumigames admin clear-exit parkour");
    }
    @Test void durationZeroCanBeSavedAndPositiveLimitRestored() throws Exception {
        GameCommands commands = new GameCommands(plugin); commands.option(arena, "duration", "0");
        assertTrue(arena.problems().isEmpty()); assertEquals("No time limit", arena.timeLimitLabel()); store.saveArenas();
        Store loaded = new Store(plugin); loaded.load(); assertEquals(0, loaded.arenas.get(arena.id).duration);
        commands.option(arena, "duration", "600"); assertTrue(arena.timed()); assertEquals("600s time limit", arena.timeLimitLabel());
        assertThrows(IllegalArgumentException.class, () -> commands.option(arena, "duration", "-1"));
    }
    @Test void unlimitedJuggernautEffectHasNoExpiry() {
        arena.duration = 0; assertEquals(org.bukkit.potion.PotionEffect.INFINITE_DURATION, GameEngine.effectDuration(new Match(arena)));
        arena.duration = 60; Match m = new Match(arena); m.remaining = 45; assertEquals(900, GameEngine.effectDuration(m));
    }

    @Test void manualCheckpointCanAdvanceOrRewindWithoutResettingTimer() throws Exception {
        Location[] plates = linkedPlates(); arena.checkpoints.put("two", new Location(world, 10, 65, 10)); Player p = player(); engine.join(p, arena, false);
        long started = engine.session(p).started;
        engine.assignCheckpoint(p.getUniqueId(), arena, "two", null); assertEquals("two", engine.session(p).checkpoint);
        engine.assignCheckpoint(p.getUniqueId(), arena, "one", plates[1]); assertEquals(plates[1], engine.spawn(engine.session(p))); assertEquals(started, engine.session(p).started);
    }
    @Test void manualOfflineSoloCheckpointIsSavedAndUsedOnJoin() throws Exception {
        Location[] plates = linkedPlates(); Player p = player(); engine.assignCheckpoint(p.getUniqueId(), arena, "one", plates[1]);
        Store loaded = new Store(plugin); loaded.load(); assertEquals("one", loaded.checkpoint(p.getUniqueId(), arena.id)); assertEquals(plates[1], loaded.checkpointSpawn(p.getUniqueId(), arena.id));
        engine.join(p, arena, false); assertEquals(plates[1], engine.spawn(engine.session(p)));
    }
    @Test void manualCheckpointWriteFailureKeepsActiveState() throws Exception {
        Location[] plates = linkedPlates(); Player p = player(); engine.join(p, arena, false); engine.checkpoint(p, "one", plates[0]);
        Files.delete(dir.resolve("progress.yml")); Files.createDirectory(dir.resolve("progress.yml"));
        assertThrows(java.io.IOException.class, () -> engine.assignCheckpoint(p.getUniqueId(), arena, "one", plates[1])); assertEquals(plates[0], engine.spawn(engine.session(p)));
    }
    @Test void manualCheckpointRejectsUnknownStagesAndInactiveRaces() {
        linkedPlates(); Player p = player();
        assertThrows(IllegalArgumentException.class, () -> engine.assignCheckpoint(p.getUniqueId(), arena, "missing", null));
        arena.mode = Arena.Mode.RACE;
        assertThrows(IllegalArgumentException.class, () -> engine.assignCheckpoint(p.getUniqueId(), arena, "one", null));
    }
    @Test void checkpointAdminCommandSupportsConsoleAndOptionalPlateTeleport() throws Exception {
        Location[] plates = linkedPlates(); Player p = player(); engine.join(p, arena, false);
        bukkit.when(() -> Bukkit.getPlayerExact("target")).thenReturn(p);
        var sender = mock(org.bukkit.command.ConsoleCommandSender.class); when(sender.hasPermission("lumigames.admin")).thenReturn(true);
        clearInvocations(p);
        new GameCommands(plugin).onCommand(sender, null, "lg", new String[]{"admin", "set-checkpoint", arena.id, "target", "one", "2", "teleport"});
        assertEquals(plates[1], engine.spawn(engine.session(p))); verify(p).teleport(plates[1], TeleportCause.PLUGIN);
    }
    @Test void assignmentDoesNotTeleportUnlessRequested() throws Exception {
        linkedPlates(); Player p = player(); engine.join(p, arena, false); bukkit.when(() -> Bukkit.getPlayerExact("target")).thenReturn(p);
        var sender = mock(org.bukkit.command.ConsoleCommandSender.class); when(sender.hasPermission("lumigames.admin")).thenReturn(true); clearInvocations(p);
        new GameCommands(plugin).setPlayerCheckpoint(sender, new String[]{arena.id, "target", "one"});
        assertEquals("one", engine.session(p).checkpoint); verify(p, never()).teleport(any(Location.class), any(TeleportCause.class));
    }
    @Test void checkpointCommandRejectsNonAdminsAndInvalidPlateBeforeChangingProgress() throws Exception {
        linkedPlates(); Player p = player(); bukkit.when(() -> Bukkit.getPlayerExact("target")).thenReturn(p);
        var sender = mock(org.bukkit.command.ConsoleCommandSender.class); GameCommands commands = new GameCommands(plugin);
        assertThrows(IllegalArgumentException.class, () -> commands.setPlayerCheckpoint(sender, new String[]{arena.id, "target", "one"}));
        when(sender.hasPermission("lumigames.admin")).thenReturn(true);
        assertThrows(IllegalArgumentException.class, () -> commands.setPlayerCheckpoint(sender, new String[]{arena.id, "target", "one", "3"})); assertNull(store.checkpoint(p.getUniqueId(), arena.id));
    }
    @Test void blockedManualTeleportKeepsAssignedCheckpointAndRecovery() throws Exception {
        Location[] plates = linkedPlates(); Player p = player(); engine.join(p, arena, false); bukkit.when(() -> Bukkit.getPlayerExact("target")).thenReturn(p);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(false);
        var sender = mock(org.bukkit.command.ConsoleCommandSender.class); when(sender.hasPermission("lumigames.admin")).thenReturn(true);
        new GameCommands(plugin).setPlayerCheckpoint(sender, new String[]{arena.id, "target", "one", "2", "teleport"});
        assertEquals(plates[1], engine.spawn(engine.session(p))); assertTrue(engine.recovery(p.getUniqueId()).exists()); assertFalse(engine.session(p).restoring);
        verify(sender).sendMessage("Checkpoint saved, but the teleport was blocked. The player can retry with /lg revert.");
    }
    @Test void explicitOfflineUuidCanBeAssignedAndCannotBeTeleported() throws Exception {
        linkedPlates(); UUID offline = UUID.randomUUID(); var sender = mock(org.bukkit.command.ConsoleCommandSender.class); when(sender.hasPermission("lumigames.admin")).thenReturn(true);
        GameCommands commands = new GameCommands(plugin);
        assertThrows(IllegalArgumentException.class, () -> commands.setPlayerCheckpoint(sender, new String[]{arena.id, offline.toString(), "one", "teleport"})); assertNull(store.checkpoint(offline, arena.id));
        commands.setPlayerCheckpoint(sender, new String[]{arena.id, offline.toString(), "one"}); assertEquals("one", store.checkpoint(offline, arena.id));
    }

}
