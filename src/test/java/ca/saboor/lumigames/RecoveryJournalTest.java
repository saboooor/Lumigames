package ca.saboor.lumigames;

import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import org.bukkit.inventory.PlayerInventory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RecoveryJournalTest extends GameEngineFixture {
    @Test void freshLoginBeforeTheReturnWorldLoadsStillRecoversWhenItBecomesAvailable() {
        Player p = player();
        UUID worldId = world.getUID();
        engine.join(p, arena, false);
        clearInvocations(p);
        var restarted = new GameEngine(plugin, store);
        bukkit.when(() -> Bukkit.getWorld(worldId)).thenReturn(null);
        bukkit.when(() -> Bukkit.getWorld("world")).thenReturn(null);
        restarted.recover(p);
        assertTrue(restarted.pending(p));
        verify(p, never()).saveData();
        bukkit.when(() -> Bukkit.getWorld(worldId)).thenReturn(world);
        bukkit.when(() -> Bukkit.getWorld("world")).thenReturn(world);
        restarted.tick();
        verify(p).saveData();
        assertFalse(restarted.pending(p));
    }

    @Test void unloadedFixedExitCannotSilentlyFallBackToTheEntryWorld() {
        Player p = player();
        UUID exitId = UUID.randomUUID();
        World exit = mock(World.class);
        when(exit.getUID()).thenReturn(exitId);
        when(exit.getName()).thenReturn("exit");
        bukkit.when(() -> Bukkit.getWorld(exitId)).thenReturn(exit);
        bukkit.when(() -> Bukkit.getWorld("exit")).thenReturn(exit);
        arena.exit = new Location(exit, 90, 80, 70, 120, -25);
        engine.join(p, arena, false);
        assertTrue(engine.pending(p));
        clearInvocations(p);
        var restarted = new GameEngine(plugin, store);
        bukkit.when(() -> Bukkit.getWorld(exitId)).thenReturn(null);
        bukkit.when(() -> Bukkit.getWorld("exit")).thenReturn(null);
        restarted.recover(p);
        restarted.tick();
        verify(p, never()).teleport(any(Location.class), any(TeleportCause.class));
        verify(p, never()).saveData();
        assertTrue(restarted.pending(p));
        bukkit.when(() -> Bukkit.getWorld(exitId)).thenReturn(exit);
        bukkit.when(() -> Bukkit.getWorld("exit")).thenReturn(exit);
        restarted.tick();
        verify(p).teleport(arena.exit, TeleportCause.PLUGIN);
        verify(p).saveData();
        assertFalse(restarted.pending(p));
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void correctedExitIsUsedEvenWhileThePreviousWorldRemainsOffline(boolean login) throws Exception {
        Player p = player();
        engine.join(p, arena, false);
        var path = engine.recovery(p.getUniqueId()).toPath();
        String original = Files.readString(path);
        String unavailable = original.replaceFirst("world: world", "world: missing");
        assertNotEquals(original, unavailable);
        Files.writeString(path, unavailable);
        var pending = login ? new GameEngine(plugin, store) : engine;
        clearInvocations(p);
        if (login) pending.recover(p);
        else pending.leave(p);
        pending.tick();
        pending.tick();
        verify(p, never()).teleport(any(Location.class), any(TeleportCause.class));
        verify(plugin).error(eq(p), contains("missing"));
        assertTrue(pending.pending(p));
        Files.writeString(path, original);
        pending.tick();
        verify(p).teleport(new Location(world, 50, 70, 50), TeleportCause.PLUGIN);
        verify(p).saveData();
        assertFalse(pending.pending(p));
    }

    @Test void unreadableCoordinatesCannotBeCoercedToAZeroBlockReturn() throws Exception {
        Player p = player();
        engine.join(p, arena, false);
        var path = engine.recovery(p.getUniqueId()).toPath();
        String original = Files.readString(path);
        String damaged = original.replaceFirst("x: 50.0", "x: unreadable");
        assertNotEquals(original, damaged);
        Files.writeString(path, damaged);
        clearInvocations(p);
        new GameEngine(plugin, store).recover(p);
        verify(p, never()).teleport(any(Location.class), any(TeleportCause.class));
        assertEquals(damaged, Files.readString(path));
    }

    @Test void failedItemDeserializationCannotTurnAnOccupiedSlotIntoAnEmptyOne() throws Exception {
        Player p = player();
        engine.join(p, arena, false);
        var file = engine.recovery(p.getUniqueId());
        var yaml = DataFiles.read(file);
        List<Object> inventory = new ArrayList<>(yaml.getList("snapshot.inventory"));
        inventory.set(3, Map.of("==", "org.bukkit.inventory.ItemStack", "type", "NOT_AN_ITEM"));
        yaml.set("snapshot.inventory", inventory);
        DataFiles.save(yaml, file);
        String damaged = Files.readString(file.toPath());
        clearInvocations(p, p.getInventory());
        new GameEngine(plugin, store).recover(p);
        verify(p.getInventory(), never()).setContents(any());
        verify(p, never()).saveData();
        assertEquals(damaged, Files.readString(file.toPath()));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void retryWaitsForTheReturnWorldAndUsesItsReloadedInstance(boolean login) {
        Player p = player();
        UUID worldId = world.getUID();
        engine.join(p, arena, false);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(false);
        engine.finish(p);
        if (login) { engine.disconnect(p); engine.recover(p); }
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(true);
        clearInvocations(p);
        bukkit.when(() -> Bukkit.getWorld(worldId)).thenReturn(null);
        bukkit.when(() -> Bukkit.getWorld("world")).thenReturn(null);
        engine.tick();
        verify(p, never()).teleport(any(Location.class), any(TeleportCause.class));
        assertTrue(engine.pending(p));
        assertEquals(0, store.stat(p.getUniqueId(), arena.id, "wins"));

        World reloaded = mock(World.class);
        when(reloaded.getUID()).thenReturn(worldId);
        when(reloaded.getName()).thenReturn("world");
        bukkit.when(() -> Bukkit.getWorld(worldId)).thenReturn(reloaded);
        bukkit.when(() -> Bukkit.getWorld("world")).thenReturn(reloaded);
        engine.tick();
        verify(p).teleport(new Location(reloaded, 50, 70, 50), TeleportCause.PLUGIN);
        verify(p).saveData();
        assertFalse(engine.pending(p));
        assertEquals(1, store.stat(p.getUniqueId(), arena.id, "wins"));
    }

    @Test void aDeadPlayersRespawnCannotUseAnUnloadedReturnWorld() {
        Player p = player();
        engine.join(p, arena, false);
        when(p.isDead()).thenReturn(true);
        engine.leave(p);
        UUID worldId = world.getUID();
        bukkit.when(() -> Bukkit.getWorld(worldId)).thenReturn(null);
        PlayerRespawnEvent event = mock(PlayerRespawnEvent.class);
        when(event.getPlayer()).thenReturn(p);
        new GameListener(plugin).respawn(event);
        verify(event, never()).setRespawnLocation(any(Location.class));
        assertTrue(engine.pending(p));
    }

    @Test void unreadableReplacementCannotSendARespawningPlayerToTheOldExit() throws Exception {
        Player p = player();
        engine.join(p, arena, false);
        var path = engine.recovery(p.getUniqueId()).toPath();
        String original = Files.readString(path);
        Files.writeString(path, "snapshot: {}");
        when(p.isDead()).thenReturn(true);
        engine.leave(p);
        var event = mock(PlayerRespawnEvent.class);
        when(event.getPlayer()).thenReturn(p);
        new GameListener(plugin).respawn(event);
        verify(event, never()).setRespawnLocation(any(Location.class));
        assertTrue(engine.pending(p));
        Files.writeString(path, original);
        when(p.isDead()).thenReturn(false);
        engine.tick();
        assertFalse(engine.pending(p));
    }

    @Test void changingTheTeleportArgumentCannotRedirectTheNextRetry() {
        Player p = player();
        engine.join(p, arena, false);
        clearInvocations(p);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenAnswer(call -> {
            call.<Location>getArgument(0).setX(5);
            return false;
        }).thenReturn(true);
        engine.leave(p);
        clearInvocations(p);
        engine.tick();
        verify(p).teleport(new Location(world, 50, 70, 50), TeleportCause.PLUGIN);
        assertFalse(engine.pending(p));
    }

    enum Callback { TELEPORT, INVENTORY, SAVE }

    static Stream<Arguments> disconnects() {
        return Stream.of(Callback.values()).flatMap(stage -> Stream.of(Arguments.of(stage, false), Arguments.of(stage, true)));
    }

    private void duringRestore(Player p, Callback stage, Runnable action) {
        PlayerInventory inventory = p.getInventory();
        switch (stage) {
            case TELEPORT -> doAnswer(call -> { action.run(); return true; }).doReturn(true)
                .when(p).teleport(any(Location.class), eq(TeleportCause.PLUGIN));
            case INVENTORY -> doAnswer(call -> { action.run(); return null; }).doNothing().when(inventory).setContents(any());
            case SAVE -> doAnswer(call -> { action.run(); return null; }).doNothing().when(p).saveData();
        }
    }

    @ParameterizedTest @MethodSource("disconnects")
    void disconnectDuringRecoveryCannotConsumeTheBackupOrPayTheOldConnection(Callback stage, boolean login) {
        Player p = player();
        UUID id = p.getUniqueId();
        arena.rewards.add("reward {player}");
        engine.join(p, arena, false);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(false);
        engine.finish(p);
        if (login) engine.disconnect(p);
        clearInvocations(p, p.getInventory());
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(true);
        duringRestore(p, stage, () -> engine.disconnect(p));
        engine.recover(p);
        assertNull(engine.session(p));
        assertTrue(engine.recovery(id).isFile());
        if (stage != Callback.SAVE) verify(p, never()).saveData();
        assertEquals(0, store.stat(id, arena.id, "wins"));
        bukkit.verify(() -> Bukkit.dispatchCommand(any(), anyString()), never());

        Player replacement = player();
        when(replacement.getUniqueId()).thenReturn(id);
        bukkit.when(() -> Bukkit.getPlayer(id)).thenReturn(replacement);
        engine.recover(replacement);
        engine.tick();
        verify(replacement).saveData();
        assertFalse(engine.pending(replacement));
        assertEquals(1, store.stat(id, arena.id, "wins"));
        bukkit.verify(() -> Bukkit.dispatchCommand(any(), eq("reward Player")));
    }

    @ParameterizedTest @EnumSource(Callback.class)
    void deathDuringRecoveryWaitsForRespawnBeforeCompleting(Callback stage) {
        Player p = player();
        engine.join(p, arena, false);
        duringRestore(p, stage, () -> when(p.isDead()).thenReturn(true));
        engine.finish(p);
        engine.tick();
        assertTrue(engine.recovery(p.getUniqueId()).isFile());
        assertEquals(0, store.stat(p.getUniqueId(), arena.id, "wins"));
        when(p.isDead()).thenReturn(false);
        engine.recover(p);
        assertFalse(engine.pending(p));
        assertEquals(1, store.stat(p.getUniqueId(), arena.id, "wins"));
    }

    @Test void rewardDuringDisconnectCannotReenterTheDepartingPlayer() {
        Player p = player();
        arena.rewards.add("requeue");
        bukkit.when(() -> Bukkit.dispatchCommand(any(), eq("requeue"))).thenAnswer(call -> {
            engine.join(p, arena, false);
            return true;
        });
        engine.join(p, arena, false);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(false, true);
        engine.finish(p);
        engine.disconnect(p);
        assertEquals(1, store.stat(p.getUniqueId(), arena.id, "wins"));
        bukkit.verify(() -> Bukkit.dispatchCommand(any(), eq("requeue")));
        assertFalse(engine.pending(p));
        assertTrue(engine.matches.isEmpty());
        engine.join(p, arena, false);
        assertTrue(engine.active(engine.session(p)));
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void missingJournalDuringLoginRetryCannotReleaseTemporaryGearOrLoseTheBackup(boolean disconnect) throws Exception {
        Player p = player();
        engine.join(p, arena, false);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(false);
        engine.disconnect(p);
        engine.recover(p);
        var file = engine.recovery(p.getUniqueId()).toPath();
        String original = Files.readString(file);
        Files.delete(file);
        assertTrue(engine.pending(p));
        engine.join(p, arena, false);
        assertNull(engine.session(p));
        if (disconnect) engine.disconnect(p);
        else engine.tick();
        assertEquals(original, Files.readString(file));
        assertTrue(engine.pending(p));
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(true);
        engine.recover(p);
        verify(p).saveData();
        assertFalse(engine.pending(p));
    }

    @ParameterizedTest @EnumSource(Callback.class)
    void disappearanceInsideADisconnectCallbackDoesNotDiscardTheOnlyBackup(Callback stage) throws Exception {
        Player p = player();
        engine.join(p, arena, false);
        var file = engine.recovery(p.getUniqueId()).toPath();
        String original = Files.readString(file);
        duringRestore(p, stage, () -> assertDoesNotThrow(() -> Files.delete(file)));
        engine.disconnect(p);
        assertNull(engine.session(p));
        assertTrue(engine.pending(p));
        assertEquals(original, Files.readString(file));
        engine.recover(p);
        assertFalse(engine.pending(p));
        verify(p, atLeastOnce()).setHealth(16.0);
    }

    @Test void aBlockedTeleportThatRemovesTheFileStillLeavesThePlayerRecoverable() throws Exception {
        Player p = player();
        engine.join(p, arena, false);
        var file = engine.recovery(p.getUniqueId()).toPath();
        String original = Files.readString(file);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenAnswer(call -> {
            Files.delete(file);
            return false;
        }).thenReturn(true);
        engine.disconnect(p);
        assertEquals(original, Files.readString(file));
        engine.recover(p);
        verify(p).saveData();
        assertFalse(engine.pending(p));
    }

    @Test void liveReturnRechecksTheJournalAfterTeleportBeforeChangingInventory() throws Exception {
        Player p = player();
        engine.join(p, arena, false);
        var file = engine.recovery(p.getUniqueId());
        var corrected = DataFiles.read(file);
        corrected.set("snapshot.health", 12.0);
        clearInvocations(p, p.getInventory());
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenAnswer(call -> {
            DataFiles.save(corrected, file);
            return true;
        }).thenReturn(true);
        engine.leave(p);
        assertTrue(engine.pending(p));
        assertTrue(file.exists());
        verify(p.getInventory(), never()).setContents(any());
        verify(p, never()).saveData();
        engine.tick();
        verify(p).setHealth(12.0);
        verify(p).saveData();
        assertFalse(engine.pending(p));
    }

    @Test void liveSaveCallbackCannotDeleteACorrectedJournalOrPayEarly() throws Exception {
        Player p = player();
        arena.rewards.add("give {player} diamond");
        engine.join(p, arena, false);
        var file = engine.recovery(p.getUniqueId());
        var corrected = DataFiles.read(file);
        corrected.set("snapshot.health", 13.0);
        doAnswer(call -> { DataFiles.save(corrected, file); return null; }).doNothing().when(p).saveData();
        engine.finish(p);
        assertTrue(file.exists());
        assertTrue(engine.pending(p));
        assertEquals(0, store.stat(p.getUniqueId(), arena.id, "wins"));
        bukkit.verify(() -> Bukkit.dispatchCommand(any(), anyString()), never());
        engine.tick();
        engine.tick();
        assertFalse(engine.pending(p));
        verify(p).setHealth(13.0);
        assertEquals(1, store.stat(p.getUniqueId(), arena.id, "wins"));
        bukkit.verify(() -> Bukkit.dispatchCommand(any(), eq("give Player diamond")));
    }

    @Test void loginRetrySeesAnInPlaceEditWithUnchangedSizeAndTimestamp() throws Exception {
        Player p = player();
        engine.join(p, arena, false);
        GameEngine restarted = new GameEngine(plugin, store);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(false, true);
        restarted.recover(p);
        var file = restarted.recovery(p.getUniqueId()).toPath();
        var modified = Files.getLastModifiedTime(file);
        String original = Files.readString(file);
        String changed = original.replace("health: 16.0", "health: 12.0");
        assertNotEquals(original, changed);
        assertEquals(original.length(), changed.length());
        Files.writeString(file, changed);
        Files.setLastModifiedTime(file, modified);
        restarted.tick();
        verify(p).setHealth(12.0);
        verify(p, never()).setHealth(16.0);
        assertFalse(restarted.pending(p));
    }

    @Test void reconnectingWinnerRereadsCorrectionsAndOnlyPaysAfterSuccessfulSave() throws Exception {
        Player p = player();
        arena.rewards.add("give {player} diamond");
        engine.join(p, arena, false);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(false);
        engine.finish(p);
        engine.disconnect(p);
        var file = engine.recovery(p.getUniqueId());
        var corrected = DataFiles.read(file);
        corrected.set("snapshot.health", 10.0);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(true);
        doAnswer(call -> { DataFiles.save(corrected, file); return null; }).doNothing().when(p).saveData();
        engine.recover(p);
        assertTrue(engine.pending(p));
        assertTrue(file.exists());
        assertEquals(0, store.stat(p.getUniqueId(), arena.id, "wins"));
        engine.tick();
        engine.recover(p);
        engine.tick();
        verify(p).setHealth(10.0);
        assertFalse(engine.pending(p));
        assertEquals(1, store.stat(p.getUniqueId(), arena.id, "wins"));
        bukkit.verify(() -> Bukkit.dispatchCommand(any(), eq("give Player diamond")));
    }

    @Test void replacingAWinningJournalWithAnotherSessionInTheSameArenaDoesNotPay() throws Exception {
        Player p = player();
        arena.rewards.add("give {player} diamond");
        engine.join(p, arena, false);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(false);
        engine.finish(p);
        engine.disconnect(p);
        var file = engine.recovery(p.getUniqueId());
        var other = DataFiles.read(file);
        other.set("session", UUID.randomUUID().toString());
        other.set("snapshot.health", 11.0);
        DataFiles.save(other, file);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(true);
        engine.recover(p);
        engine.tick();
        verify(p).setHealth(11.0);
        verify(p).saveData();
        assertFalse(engine.pending(p));
        assertEquals(0, store.stat(p.getUniqueId(), arena.id, "wins"));
        bukkit.verify(() -> Bukkit.dispatchCommand(any(), anyString()), never());
    }

    @Test void legacyJournalWithoutSessionStillRestoresTheWholePlayer() throws Exception {
        Player p = player();
        engine.join(p, arena, false);
        var file = engine.recovery(p.getUniqueId());
        var legacy = DataFiles.read(file);
        legacy.set("session", null);
        legacy.set("player", null);
        legacy.set("snapshot.level", 23);
        legacy.set("snapshot.exp", .25);
        legacy.set("snapshot.total-exp", 135);
        DataFiles.save(legacy, file);
        var restarted = new GameEngine(plugin, store);
        restarted.recover(p);
        verify(p).setHealth(16.0);
        verify(p).setLevel(23);
        verify(p).setExp(.25f);
        verify(p).setTotalExperience(135);
        verify(p).saveData();
        assertFalse(restarted.pending(p));
    }

    @Test void liveRecoveryKeepsTheOnlySnapshotIfTheJournalDisappears() throws Exception {
        Player p = player();
        engine.join(p, arena, false);
        var file = engine.recovery(p.getUniqueId());
        String original = Files.readString(file.toPath());
        Files.delete(file.toPath());
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(false, true);
        engine.disconnect(p);
        assertEquals(original, Files.readString(file.toPath()));
        GameEngine restarted = new GameEngine(plugin, store);
        restarted.recover(p);
        verify(p).setHealth(16.0);
        verify(p).saveData();
        assertFalse(restarted.pending(p));
    }

    @Test void replacementDuringInventoryChangeIsRereadBeforePlayerSave() throws Exception {
        Player p = player();
        engine.join(p, arena, false);
        var file = engine.recovery(p.getUniqueId());
        var corrected = DataFiles.read(file);
        corrected.set("snapshot.level", 33);
        PlayerInventory inventory = p.getInventory();
        doAnswer(call -> { DataFiles.save(corrected, file); return null; }).doNothing()
            .when(inventory).setContents(any());
        engine.leave(p);
        verify(p, never()).saveData();
        assertTrue(engine.pending(p));
        engine.tick();
        verify(p).setLevel(33);
        verify(p).saveData();
        assertFalse(engine.pending(p));
    }

    @Test void replacingActiveJournalWithInvalidDataDoesNotConsumeOriginalState() throws Exception {
        Player p = player();
        engine.join(p, arena, false);
        var file = engine.recovery(p.getUniqueId()).toPath();
        String original = Files.readString(file);
        Files.writeString(file, "snapshot: {}");
        clearInvocations(p, p.getInventory());
        engine.leave(p);
        engine.tick();
        assertEquals("snapshot: {}", Files.readString(file));
        verify(p, never()).saveData();
        verify(p.getInventory(), never()).setContents(any());
        assertTrue(engine.pending(p));
        Files.writeString(file, original);
        engine.tick();
        verify(p).setHealth(16.0);
        verify(p).saveData();
        assertFalse(engine.pending(p));
    }

    @Test void commandsChangedDuringBlockedReturnAreWithheldEvenWithoutADisconnect() {
        Player p = player();
        arena.rewards.add("give {player} gold_ingot");
        engine.join(p, arena, false);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(false, true);
        engine.finish(p);
        arena.rewards.clear();
        arena.rewards.add("give {player} diamond");
        engine.tick();
        assertEquals(1, store.stat(p.getUniqueId(), arena.id, "wins"));
        bukkit.verify(() -> Bukkit.dispatchCommand(any(), anyString()), never());
    }

    @Test void aJournalFromAnotherPlayerCannotReplaceThePlayersInventory() throws Exception {
        Player first = player(), second = player();
        engine.join(first, arena, false);
        engine.join(second, arena, false);
        var foreign = engine.recovery(second.getUniqueId()).toPath();
        var target = engine.recovery(first.getUniqueId()).toPath();
        String own = Files.readString(target);
        Files.copy(foreign, target, StandardCopyOption.REPLACE_EXISTING);
        clearInvocations(first, first.getInventory());
        engine.leave(first);
        engine.tick();
        engine.tick();
        verify(first, never()).saveData();
        verify(first.getInventory(), never()).setContents(any());
        assertTrue(engine.pending(first));
        assertEquals(Files.readString(foreign), Files.readString(target));
        verify(plugin, times(1)).failure(eq(first), contains("recovery file"), any(Exception.class));
        Files.writeString(target, own);
        engine.tick();
        assertFalse(engine.pending(first));
        verify(first).saveData();
        assertTrue(engine.pending(second));
    }

    @Test void invalidRecoveryDoesNotSendAnErrorOnEveryRetry() throws Exception {
        Player p = player();
        engine.join(p, arena, false);
        var file = engine.recovery(p.getUniqueId()).toPath();
        String original = Files.readString(file);
        Files.writeString(file, "snapshot: {}");
        engine.leave(p);
        for (int i = 0; i < 10; i++) engine.tick();
        verify(plugin, times(1)).failure(eq(p), contains("recovery file"), any(Exception.class));
        Files.writeString(file, original);
        engine.tick();
        assertFalse(engine.pending(p));
    }

    static Stream<Arguments> brokenSnapshots() {
        return Stream.of(
            Arguments.of("health", "invalid"), Arguments.of("health", Double.NaN),
            Arguments.of("food", 12.5), Arguments.of("saturation", 1e90),
            Arguments.of("exhaustion", Double.NEGATIVE_INFINITY),
            Arguments.of("level", null), Arguments.of("level", -1),
            Arguments.of("exp", 1.5), Arguments.of("total-exp", Long.MAX_VALUE),
            Arguments.of("flight", "false"), Arguments.of("flying", 1),
            Arguments.of("walk-speed", 4.0), Arguments.of("fly-speed", -3.0),
            Arguments.of("fire", null), Arguments.of("air", "300"),
            Arguments.of("fall", Double.POSITIVE_INFINITY), Arguments.of("absorption", -1.0),
            Arguments.of("effects", null), Arguments.of("effects", List.of("unreadable")),
            Arguments.of("inventory", Collections.nCopies(41, "unreadable")),
            Arguments.of("inventory", Collections.nCopies(40, null))
        );
    }

    @ParameterizedTest(name = "bad recovery {0} = {1}")
    @MethodSource("brokenSnapshots")
    void brokenSnapshotFieldsNeverStartOrConsumeRecovery(String field, Object value) throws Exception {
        Player p = player();
        engine.join(p, arena, false);
        var file = engine.recovery(p.getUniqueId());
        var bad = DataFiles.read(file);
        bad.set("snapshot." + field, value);
        DataFiles.save(bad, file);
        String saved = Files.readString(file.toPath());
        clearInvocations(p, p.getInventory());
        var restarted = new GameEngine(plugin, store);
        restarted.recover(p);
        restarted.tick();
        verify(p, never()).teleport(any(Location.class), any(TeleportCause.class));
        verify(p.getInventory(), never()).setContents(any());
        verify(p, never()).saveData();
        assertEquals(saved, Files.readString(file.toPath()));
        assertTrue(restarted.pending(p));
    }

    @Test void badReturnLocationNeverFallsBackToAnUnintendedWorld() throws Exception {
        Player p = player();
        engine.join(p, arena, false);
        var file = engine.recovery(p.getUniqueId());
        var bad = DataFiles.read(file);
        bad.set("return", "unreadable");
        DataFiles.save(bad, file);
        clearInvocations(p, p.getInventory());
        new GameEngine(plugin, store).recover(p);
        verify(p, never()).teleport(any(Location.class), any(TeleportCause.class));
        verify(p, never()).saveData();
        assertTrue(file.exists());
    }

    @Test void aBackupCreatedWhileClosingInventoryPreventsEntryDespiteCachedMiss() throws Exception {
        Player p = player();
        var file = engine.recovery(p.getUniqueId()).toPath();
        doAnswer(call -> {
            assertFalse(engine.pending(p));
            Files.createDirectories(file.getParent());
            Files.writeString(file, "older player backup");
            return null;
        }).when(p).closeInventory();
        engine.join(p, arena, false);
        assertNull(engine.session(p));
        assertEquals("older player backup", Files.readString(file));
        assertTrue(engine.pending(p));
        verify(p.getInventory(), never()).clear();
    }

    @Test void normalNegativeAirAndFireAndBackwardsFlightSpeedsSurviveReconnect() {
        Player p = player();
        when(p.getRemainingAir()).thenReturn(-12);
        when(p.getFireTicks()).thenReturn(-20);
        when(p.getFlySpeed()).thenReturn(-.5f);
        when(p.getWalkSpeed()).thenReturn(-1f);
        engine.join(p, arena, false);
        GameEngine restarted = new GameEngine(plugin, store);
        restarted.recover(p);
        verify(p).setRemainingAir(-12);
        verify(p).setFireTicks(-20);
        verify(p).setFlySpeed(-.5f);
        verify(p).setWalkSpeed(-1f);
        verify(p).saveData();
        assertFalse(restarted.pending(p));
    }
}
