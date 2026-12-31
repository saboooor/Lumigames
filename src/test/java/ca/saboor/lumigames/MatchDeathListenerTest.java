package ca.saboor.lumigames;

import org.bukkit.entity.Player;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MatchDeathListenerTest extends GameEngineFixture {
    @ParameterizedTest @EnumSource(value = Arena.Mode.class, names = {"KILLS", "LIVES", "SPLEEF", "CTF", "INFECTION", "JUGGERNAUT"})
    void cancelledDeathsDoNotChangeRolesLivesFlagsOrResults(Arena.Mode mode) {
        arena.mode = mode;
        arena.minPlayers = 2; arena.target = 1; arena.lobby = arena.start;
        arena.teams = arena.requiresTeams();
        arena.redSpawn = arena.redFlag = arena.start;
        arena.blueSpawn = arena.blueFlag = arena.start.clone().add(5, 0, 5);
        Player first = player(), second = player();
        engine.join(first, arena, false); engine.join(second, arena, false);
        Match match = engine.match(arena);
        engine.start(match);
        Player victim = mode == Arena.Mode.JUGGERNAUT ? first : second;
        Player killer = victim == first ? second : first;
        var session = engine.session(victim);
        assertTrue(engine.active(session));
        if (mode == Arena.Mode.CTF) session.carryingFlag = true;
        var event = mock(PlayerDeathEvent.class);
        when(event.getEntity()).thenReturn(victim);
        when(victim.getKiller()).thenReturn(killer);
        when(event.isCancelled()).thenReturn(true);

        var listener = new GameListener(plugin);
        listener.captureDeath(event);
        listener.death(event);
        listener.resolveDeath(event);

        assertEquals(0, store.stat(victim.getUniqueId(), arena.id, "deaths"));
        assertEquals(0, store.stat(killer.getUniqueId(), arena.id, "kills"));
        assertEquals(0, store.stat(killer.getUniqueId(), arena.id, "wins"));
        assertSame(match, engine.matches.get(arena.id));
        assertEquals(2, engine.players(match).size());
        assertEquals(1, session.lives);
        if (mode == Arena.Mode.CTF) assertTrue(session.carryingFlag);
        if (mode == Arena.Mode.INFECTION) assertEquals("blue", session.team);
        if (mode == Arena.Mode.JUGGERNAUT) assertEquals(first.getUniqueId(), match.juggernaut);
    }

    @Test void aRejoiningKillerDoesNotGetCreditForThePreviousSessionsHit() {
        arena.mode = Arena.Mode.KILLS;
        arena.minPlayers = 2; arena.target = 1; arena.lobby = arena.start; arena.lateJoin = true;
        Player victim = player(), killer = player();
        engine.join(victim, arena, false); engine.join(killer, arena, false);
        engine.start(engine.match(arena));
        var event = mock(PlayerDeathEvent.class);
        when(event.getEntity()).thenReturn(victim);
        when(victim.getKiller()).thenReturn(killer);
        var listener = new GameListener(plugin);
        listener.captureDeath(event);
        listener.death(event);
        engine.leave(killer);
        engine.join(killer, arena, false);
        listener.resolveDeath(event);

        assertEquals(1, store.stat(victim.getUniqueId(), arena.id, "deaths"));
        assertEquals(0, store.stat(killer.getUniqueId(), arena.id, "kills"));
        assertEquals(0, store.stat(killer.getUniqueId(), arena.id, "wins"));
        assertTrue(engine.active(engine.session(killer)));
    }

    @Test void aLobbyDeathCannotSpendALifeInAMatchStartedByAListener() {
        arena.mode = Arena.Mode.LIVES;
        arena.minPlayers = 2; arena.lobby = arena.start;
        Player victim = player(), other = player();
        engine.join(victim, arena, false); engine.join(other, arena, false);
        var event = mock(PlayerDeathEvent.class);
        when(event.getEntity()).thenReturn(victim);
        var listener = new GameListener(plugin);
        listener.captureDeath(event);
        engine.start(engine.match(arena));
        listener.death(event);
        listener.resolveDeath(event);

        verify(event).setKeepInventory(true);
        assertEquals(0, store.stat(victim.getUniqueId(), arena.id, "deaths"));
        assertEquals(1, engine.session(victim).lives);
        assertTrue(engine.active(engine.session(other)));
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void dropProtectionFollowsTheOriginalInventoryAcrossLobbyChanges(boolean inLobby) {
        arena.mode = Arena.Mode.LIVES;
        arena.minPlayers = 2; arena.lobby = arena.start;
        Player victim = player();
        var event = mock(PlayerDeathEvent.class);
        when(event.getEntity()).thenReturn(victim);
        var listener = new GameListener(plugin);
        if (inLobby) engine.join(victim, arena, false);
        listener.captureDeath(event);
        if (inLobby) engine.leave(victim);
        else engine.join(victim, arena, false);
        listener.death(event);
        listener.resolveDeath(event);

        verify(event, times(inLobby ? 1 : 0)).setKeepInventory(true);
        verify(event, times(inLobby ? 1 : 0)).getDrops();
        assertEquals(0, store.stat(victim.getUniqueId(), arena.id, "deaths"));
    }
}
