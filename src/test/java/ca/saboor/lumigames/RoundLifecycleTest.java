package ca.saboor.lumigames;

import java.util.List;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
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
