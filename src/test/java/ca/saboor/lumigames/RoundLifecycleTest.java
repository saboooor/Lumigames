package ca.saboor.lumigames;

import java.util.List;
import java.util.Set;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RoundLifecycleTest extends GameEngineFixture {
    @BeforeEach void lobby() {
        arena.mode = Arena.Mode.KILLS;
        arena.minPlayers = 2;
        arena.lobby = new Location(world, 3, 65, 3);
        arena.redSpawn = arena.start;
        arena.blueSpawn = new Location(world, 10, 65, 10);
    }

    private Match join(Player... participants) {
        for (Player p : participants) engine.join(p, arena, false);
        return engine.matches.get(arena.id);
    }

    @ParameterizedTest @ValueSource(strings = {"lumigames.play", "lumigames.arena.parkour", "lumigames.spectate"})
    void inventoryCloseCanRevokeAdmissionBeforeTheSnapshot(String permission) {
        Player p = player();
        arena.requirePermission = true;
        boolean spectate = permission.equals("lumigames.spectate");
        doAnswer(call -> {
            when(p.hasPermission(permission)).thenReturn(false);
            return null;
        }).doNothing().when(p).closeInventory();
        engine.join(p, arena, spectate);
        assertFalse(engine.pending(p));
        assertTrue(engine.matches.isEmpty());
        verify(p, never()).teleport(any(Location.class), any(TeleportCause.class));
        verify(p.getInventory(), never()).clear();
        when(p.hasPermission(permission)).thenReturn(true);
        engine.join(p, arena, spectate);
        assertEquals(spectate, engine.session(p).spectator);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void mountingOrTakingAPassengerDuringInventoryCloseCancelsEntry(boolean mounted) {
        Player p = player(), other = player();
        Match match = join(other);
        doAnswer(call -> {
            if (mounted) when(p.isInsideVehicle()).thenReturn(true);
            else when(p.getPassengers()).thenReturn(List.of(other));
            return null;
        }).when(p).closeInventory();
        engine.join(p, arena, false);
        assertFalse(engine.pending(p));
        assertEquals(List.of(engine.session(other)), engine.players(match));
        verify(p, never()).teleport(any(Location.class), any(TeleportCause.class));
        verify(p.getInventory(), never()).clear();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void lobbyBoundaryAndRespawnUseTheLobbyUntilTheRoundStarts(boolean countdown) {
        arena.teams = true;
        Player first = player(), other = player();
        Match match = join(first, other);
        if (countdown) engine.tick();
        var listener = new GameListener(plugin);
        PlayerMoveEvent move = mock(PlayerMoveEvent.class);
        when(move.getPlayer()).thenReturn(first);
        when(move.getFrom()).thenReturn(arena.lobby);
        when(move.getTo()).thenReturn(new Location(world, -1, 65, 3));
        listener.move(move);
        verify(move).setTo(arena.lobby);
        PlayerRespawnEvent respawn = mock(PlayerRespawnEvent.class);
        when(respawn.getPlayer()).thenReturn(first);
        listener.respawn(respawn);
        verify(respawn).setRespawnLocation(arena.lobby);
        engine.start(match);
        assertEquals(arena.redSpawn, engine.spawn(engine.session(first)));
        verify(first).teleport(arena.redSpawn, TeleportCause.PLUGIN);
    }

    @Test void leavingAndRejoiningBeforeTheNextTickCannotKeepTheJuggernautRole() {
        arena.mode = Arena.Mode.JUGGERNAUT;
        arena.lateJoin = true;
        Player boss = player(), next = player(), other = player();
        Match match = join(boss, next, other);
        engine.start(match);
        assertEquals(boss.getUniqueId(), match.juggernaut);
        engine.leave(boss);
        clearInvocations(boss);
        engine.join(boss, arena, false);
        engine.tick();
        assertEquals(next.getUniqueId(), match.juggernaut);
        verify(boss, never()).addPotionEffect(any());
        verify(next).addPotionEffect(any());
        engine.died(other, next);
        assertEquals(1, engine.session(next).score);
    }

    @ParameterizedTest @EnumSource(value = GameMode.class, names = {"SURVIVAL", "SPECTATOR", "ADVENTURE"})
    void refusedEntryModeRestoresTheOriginalStateAndDoesNotConsumeASlot(GameMode required) {
        Player p = player();
        p.setGameMode(GameMode.CREATIVE);
        arena.breakBlocks = required == GameMode.SURVIVAL;
        doNothing().when(p).setGameMode(required);
        engine.join(p, arena, required == GameMode.SPECTATOR);
        assertFalse(engine.pending(p));
        assertTrue(engine.matches.isEmpty());
        assertEquals(GameMode.CREATIVE, p.getGameMode());
        assertEquals(0, store.stat(p.getUniqueId(), arena.id, "plays"));
        verify(p).saveData();
    }

    @Test void failedLobbyKitChangeRestoresThePlayerInsteadOfLeavingAPartialLoadout() {
        Player p = player();
        join(p);
        var inventory = p.getInventory();
        doThrow(new IllegalStateException("kit unavailable")).when(inventory).clear();
        new GameCommands(plugin).loadout(p, "default");
        assertFalse(engine.pending(p));
        assertTrue(engine.matches.isEmpty());
        verify(p).saveData();
        verify(plugin, never()).message(eq(p), contains("Selected loadout"));
    }

    @Test void aLobbyTeleportCannotStartAMatchBeforeThePlayerHasJoined() throws Exception {
        Player first = player(), other = player();
        Match match = join(first);
        GameCommands commands = new GameCommands(plugin);
        String[] start = {"start", arena.id};
        when(other.teleport(arena.lobby, TeleportCause.PLUGIN)).thenAnswer(call -> {
            assertThrows(IllegalArgumentException.class, () -> commands.admin(first, start));
            return true;
        });
        engine.join(other, arena, false);
        assertEquals(Match.Phase.WAITING, match.phase);
        commands.admin(first, start);
        assertEquals(Match.Phase.RUNNING, match.phase);
        verify(first).teleport(arena.start, TeleportCause.PLUGIN);
        verify(other).teleport(arena.start, TeleportCause.PLUGIN);
    }

    @Test void spawnCallbacksCannotAwardPointsOrCountDeathsBeforeTheRoundStarts() {
        arena.mode = Arena.Mode.CUSTOM;
        arena.target = 1;
        Player first = player(), last = player();
        Match match = join(first, last);
        when(last.teleport(arena.start, TeleportCause.PLUGIN)).thenAnswer(call -> {
            engine.died(last, first);
            engine.score(engine.session(first), 1);
            return true;
        });
        engine.start(match);
        assertEquals(0, store.stat(last.getUniqueId(), arena.id, "deaths"));
        assertEquals(0, store.stat(first.getUniqueId(), arena.id, "wins"));
        assertTrue(engine.active(engine.session(first)));
        assertTrue(engine.active(engine.session(last)));
        engine.score(engine.session(first), 1);
        assertEquals(1, store.stat(first.getUniqueId(), arena.id, "wins"));
    }

    @Test void startClosesLobbyChangesAndAllowsLateJoinsOnlyAfterSpawning() {
        arena.teams = true;
        arena.lateJoin = true;
        Player first = player(), other = player(), late = player();
        Match match = join(first, other);
        GameCommands commands = new GameCommands(plugin);
        when(first.teleport(arena.redSpawn, TeleportCause.PLUGIN)).thenAnswer(call -> {
            assertThrows(IllegalArgumentException.class, () -> commands.admin(first, new String[]{"start", arena.id}));
            assertThrows(IllegalArgumentException.class, () -> commands.team(other, "blue"));
            assertThrows(IllegalArgumentException.class, () -> commands.loadout(other, "default"));
            engine.join(late, arena, false);
            assertFalse(engine.pending(late));
            return true;
        });
        engine.start(match);
        engine.join(late, arena, false);
        assertTrue(engine.active(engine.session(late)));
        assertEquals(3, engine.players(match).size());
    }

    @ParameterizedTest @EnumSource(value = Arena.Mode.class, names = {"RACE", "CUSTOM", "JUGGERNAUT", "KILLS"})
    void failedOpponentSpawnNeverOpensAnUncontestedRound(Arena.Mode mode) {
        arena.mode = mode;
        arena.target = 1;
        Player first = player(), blocked = player(), observer = player();
        Match match = join(first, blocked);
        engine.join(observer, arena, true);
        when(blocked.teleport(arena.start, TeleportCause.PLUGIN)).thenReturn(false);
        engine.start(match);
        // A course or score sign can be triggered before the next tick.
        if (mode == Arena.Mode.RACE) engine.finish(first);
        if (mode == Arena.Mode.CUSTOM) engine.score(engine.session(first), 1);
        assertEquals(0, store.stat(first.getUniqueId(), arena.id, "wins"));
        assertTrue(engine.matches.isEmpty());
        for (Player p : List.of(first, blocked, observer)) assertFalse(engine.pending(p));
    }

    @Test void theConfiguredMinimumMustReachTheStartingLine() {
        arena.minPlayers = 3;
        arena.countdown = 0;
        Player first = player(), second = player(), third = player();
        join(first, second, third);
        when(third.teleport(arena.start, TeleportCause.PLUGIN)).thenReturn(false);
        engine.tick();
        assertTrue(engine.matches.isEmpty());
        for (Player p : List.of(first, second, third)) assertFalse(engine.pending(p));
    }

    @Test void missingPlayerAtSpawnKeepsTheBackupButDoesNotCountAsAnOpponent() {
        arena.mode = Arena.Mode.LIVES;
        Player first = player(), absent = player();
        Match match = join(first, absent);
        var id = absent.getUniqueId();
        bukkit.when(() -> Bukkit.getPlayer(id)).thenReturn(null);
        engine.start(match);
        assertTrue(engine.matches.isEmpty());
        assertFalse(engine.pending(first));
        assertEquals(0, store.stat(first.getUniqueId(), arena.id, "wins"));
        assertNull(engine.session(absent));
        assertTrue(engine.recovery(id).isFile());
        bukkit.when(() -> Bukkit.getPlayer(id)).thenReturn(absent);
        engine.recover(absent);
        verify(absent).saveData();
        assertFalse(engine.pending(absent));
    }

    @Test void anInterruptedSoloEntryCannotRecordAWin() {
        arena.mode = Arena.Mode.SOLO;
        Player runner = player();
        when(runner.teleport(arena.start, TeleportCause.PLUGIN)).thenAnswer(call -> {
            engine.finish(runner);
            return false;
        });
        engine.join(runner, arena, false);
        assertFalse(engine.pending(runner));
        assertEquals(0, store.stat(runner.getUniqueId(), arena.id, "plays"));
        assertEquals(0, store.stat(runner.getUniqueId(), arena.id, "wins"));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void earlierRewardCannotEraseATeammatesWinByDisconnectingThem(boolean blocked) {
        arena.mode = Arena.Mode.CUSTOM;
        arena.teams = true;
        arena.target = 1;
        arena.rewards.add("pay {uuid}");
        Player first = player(), opponent = player(), teammate = player();
        Match match = join(first, opponent, teammate);
        engine.start(match);
        String firstReward = "pay " + first.getUniqueId(), teamReward = "pay " + teammate.getUniqueId();
        bukkit.when(() -> Bukkit.dispatchCommand(any(), eq(firstReward))).thenAnswer(call -> {
            if (blocked) when(teammate.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(false, true);
            engine.disconnect(teammate);
            return true;
        });
        engine.score(engine.session(first), 1);
        assertTrue(engine.matches.isEmpty());
        assertEquals(1, store.stat(first.getUniqueId(), arena.id, "wins"));
        assertEquals(0, store.stat(opponent.getUniqueId(), arena.id, "wins"));
        assertEquals(blocked ? 0 : 1, store.stat(teammate.getUniqueId(), arena.id, "wins"));
        assertEquals(blocked, engine.pending(teammate));
        if (blocked) bukkit.verify(() -> Bukkit.dispatchCommand(any(), eq(teamReward)), never());
        engine.recover(teammate);
        engine.tick();
        assertEquals(1, store.stat(teammate.getUniqueId(), arena.id, "wins"));
        assertEquals(store.stat(first.getUniqueId(), arena.id, "best-ms"), store.stat(teammate.getUniqueId(), arena.id, "best-ms"));
        bukkit.verify(() -> Bukkit.dispatchCommand(any(), eq(firstReward)));
        bukkit.verify(() -> Bukkit.dispatchCommand(any(), eq(teamReward)));
    }

    @Test void endingInsideALateJoinDoesNotPayAPlayerWhoNeverEntered() {
        arena.mode = Arena.Mode.CUSTOM;
        arena.teams = arena.lateJoin = true;
        arena.target = 1;
        Player first = player(), opponent = player(), late = player();
        Match match = join(first, opponent);
        engine.start(match);
        when(late.teleport(arena.redSpawn, TeleportCause.PLUGIN)).thenAnswer(call -> {
            engine.score(engine.session(first), 1);
            return false;
        });
        engine.join(late, arena, false);
        assertTrue(engine.matches.isEmpty());
        assertEquals(1, store.stat(first.getUniqueId(), arena.id, "wins"));
        assertEquals(0, store.stat(late.getUniqueId(), arena.id, "plays"));
        assertEquals(0, store.stat(late.getUniqueId(), arena.id, "wins"));
        assertFalse(engine.pending(late));
    }

    @Test void missingPlayerAtTheEndRecoversOnLoginWithoutKeepingAnOrphanSession() {
        Player first = player(), absent = player();
        Match match = join(first, absent);
        engine.start(match);
        var id = absent.getUniqueId();
        bukkit.when(() -> Bukkit.getPlayer(id)).thenReturn(null);
        engine.end(match, Set.of());
        assertTrue(engine.matches.isEmpty());
        assertNull(engine.session(absent));
        assertTrue(engine.recovery(id).isFile());
        bukkit.when(() -> Bukkit.getPlayer(id)).thenReturn(absent);
        engine.recover(absent);
        assertFalse(engine.pending(absent));
        verify(absent).saveData();
    }

    @Test void aDecisiveDeathCannotRecreateTheMatchAfterTheVictimGoesOffline() {
        arena.target = 1;
        Player winner = player(), victim = player();
        engine.start(join(winner, victim));
        var id = victim.getUniqueId();
        when(winner.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenAnswer(call -> {
            bukkit.when(() -> Bukkit.getPlayer(id)).thenReturn(null);
            return true;
        });
        engine.died(victim, winner);
        assertTrue(engine.matches.isEmpty());
        assertEquals(1, store.stat(winner.getUniqueId(), arena.id, "wins"));
        assertTrue(engine.recovery(id).isFile());
    }

    @Test void replacementBetweenTicksGetsAFullCountdown() {
        arena.countdown = 1;
        Player first = player(), leaving = player(), replacement = player(), observer = player();
        Match match = join(first, leaving);
        engine.join(observer, arena, true);
        engine.tick();
        assertEquals(Match.Phase.COUNTDOWN, match.phase);
        engine.disconnect(leaving);
        engine.join(replacement, arena, false);
        engine.tick();
        assertEquals(Match.Phase.COUNTDOWN, match.phase);
        assertFalse(engine.active(engine.session(replacement)));
        engine.tick();
        assertEquals(Match.Phase.RUNNING, match.phase);
        assertTrue(engine.active(engine.session(replacement)));
    }

    @Test void departuresAboveTheMinimumDoNotResetTheCountdown() {
        arena.countdown = 1;
        Player first = player(), second = player(), extra = player(), observer = player();
        Match match = join(first, second, extra);
        engine.join(observer, arena, true);
        engine.tick();
        engine.leave(observer);
        engine.leave(extra);
        engine.tick();
        assertEquals(Match.Phase.RUNNING, match.phase);
    }

    @ParameterizedTest @EnumSource(value = Arena.Mode.class, names = {"LIVES", "SPLEEF", "INFECTION"})
    void opponentLeavingInTheLastSecondStillDecidesTheMatch(Arena.Mode mode) {
        arena.mode = mode;
        arena.teams = arena.requiresTeams();
        arena.duration = 1;
        arena.rewards.add("reward {uuid}");
        Player remaining = player(), leaving = player(), observer = player();
        Match match = join(remaining, leaving);
        engine.join(observer, arena, true);
        engine.start(match);
        engine.disconnect(leaving);
        engine.tick();
        assertEquals(1, store.stat(remaining.getUniqueId(), arena.id, "wins"));
        String command = "reward " + remaining.getUniqueId();
        bukkit.verify(() -> Bukkit.dispatchCommand(any(), eq(command)));
        assertTrue(engine.matches.isEmpty());
        for (Player p : List.of(remaining, leaving, observer)) assertFalse(engine.pending(p));
    }

    @Test void teamEliminationAtTheDeadlineRewardsEveryRemainingOpponent() {
        arena.mode = Arena.Mode.LIVES;
        arena.teams = true;
        arena.duration = 1;
        Player first = player(), blue = player(), last = player();
        Match match = join(first, blue, last);
        engine.start(match);
        engine.leave(blue);
        engine.tick();
        for (Player p : List.of(first, last)) assertEquals(1, store.stat(p.getUniqueId(), arena.id, "wins"));
        assertEquals(0, store.stat(blue.getUniqueId(), arena.id, "wins"));
    }

    @ParameterizedTest @EnumSource(value = Arena.Mode.class, names = {"LIVES", "SPLEEF", "INFECTION"})
    void contestedMatchesStillUseTheirTimeoutRules(Arena.Mode mode) {
        arena.mode = mode;
        arena.teams = arena.requiresTeams();
        arena.duration = 1;
        Player first = player(), second = player();
        Match match = join(first, second);
        engine.start(match);
        engine.tick();
        assertTrue(engine.matches.isEmpty());
        assertEquals(0, store.stat(first.getUniqueId(), arena.id, "wins"));
        assertEquals(mode == Arena.Mode.INFECTION ? 1 : 0, store.stat(second.getUniqueId(), arena.id, "wins"));
    }
}
