package ca.saboor.lumigames;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ScheduledWorkTest extends GameEngineFixture {
    @Test void shutdownInsideInventoryCloseCannotStrandAnEntrantInADisabledPlugin() {
        Player p = player();
        bukkit.when(Bukkit::getOnlinePlayers).thenReturn(List.of(p));
        doCallRealMethod().when(plugin).onDisable();
        doAnswer(call -> { plugin.onDisable(); return null; }).when(p).closeInventory();
        engine.join(p, arena, false);
        assertFalse(engine.pending(p));
        assertTrue(engine.matches.isEmpty());
        verify(p, never()).teleport(any(Location.class), any(TeleportCause.class));
        verify(p.getInventory(), never()).clear();
    }

    @Test void aReturnCallbackCannotAdmitOtherPlayersDuringShutdown() {
        Player leaving = player(), joining = player();
        engine.join(leaving, arena, false);
        bukkit.when(Bukkit::getOnlinePlayers).thenReturn(List.of(joining, leaving));
        when(leaving.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenAnswer(call -> {
            engine.join(joining, arena, false);
            return true;
        });
        doCallRealMethod().when(plugin).onDisable();
        plugin.onDisable();
        assertFalse(engine.pending(joining));
        assertFalse(engine.pending(leaving));
        assertTrue(engine.matches.isEmpty());
        verify(joining, never()).closeInventory();
        verify(leaving).saveData();
    }

    private Runnable respawnTask(Player p) {
        PlayerRespawnEvent respawn = mock(PlayerRespawnEvent.class);
        when(respawn.getPlayer()).thenReturn(p);
        new GameListener(plugin).respawn(respawn);
        var task = org.mockito.ArgumentCaptor.forClass(Runnable.class);
        verify(plugin).sync(task.capture());
        return task.getValue();
    }

    @Test void normalRespawnStillEquipsTheCurrentPlayerOnce() {
        Player p = player();
        engine.join(p, arena, false);
        clearInvocations(p, p.getInventory());
        respawnTask(p).run();
        verify(p).setHealth(20);
        verify(p.getInventory()).clear();
        verify(p, never()).saveData();
        assertTrue(engine.active(engine.session(p)));
    }

    @Test void deferredRespawnCannotReequipAPlayerWhoAlreadyDiedAgain() {
        Player p = player();
        engine.join(p, arena, false);
        Runnable task = respawnTask(p);
        when(p.isDead()).thenReturn(true);
        clearInvocations(p, p.getInventory());
        task.run();
        verify(p, never()).setHealth(anyDouble());
        verify(p.getInventory(), never()).clear();
    }

    @Test void lobbyRespawnTaskCannotResetEquipmentOnceTheRoundHasStarted() {
        arena.mode = Arena.Mode.KILLS;
        arena.minPlayers = 2;
        arena.lobby = new Location(world, 5, 65, 5);
        Player p = player();
        engine.join(p, arena, false);
        engine.join(player(), arena, false);
        Runnable task = respawnTask(p);
        engine.start(engine.match(arena));
        clearInvocations(p, p.getInventory());
        task.run();
        assertTrue(engine.active(engine.session(p)));
        verify(p, never()).setHealth(anyDouble());
        verify(p.getInventory(), never()).clear();
    }

    @Test void blockedModeOnRespawnCannotLeaveAPlayerActiveWithTheWrongAbilities() {
        Player p = player();
        engine.join(p, arena, false);
        Runnable task = respawnTask(p);
        p.setGameMode(GameMode.CREATIVE);
        doNothing().when(p).setGameMode(GameMode.ADVENTURE);
        task.run();
        assertFalse(engine.pending(p));
        assertEquals(GameMode.SURVIVAL, p.getGameMode());
        verify(p).saveData();
    }

    private void blockReturn(Player p) {
        engine.join(p, arena, false);
        when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(false);
        engine.leave(p);
        assertTrue(engine.session(p).restoring);
    }

    @Test void bulkRecoveryContinuesWhenATeleportRemovesAnotherOnlinePlayer() throws Exception {
        Player first = player(), quitting = player(), last = player();
        var online = new ArrayList<>(List.of(first, quitting, last));
        bukkit.when(Bukkit::getOnlinePlayers).thenReturn(online);
        for (Player p : online) { blockReturn(p); engine.disconnect(p); }
        var id = quitting.getUniqueId();
        when(first.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenAnswer(call -> {
            engine.disconnect(quitting);
            online.remove(quitting);
            bukkit.when(() -> Bukkit.getPlayer(id)).thenReturn(null);
            return true;
        });
        when(last.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(true);
        new GameCommands(plugin).admin(first, new String[] {"recover"});
        verify(first).saveData();
        verify(last).saveData();
        assertTrue(engine.recovery(id).isFile());
    }

    @Test void bulkRecoveryCannotConsumeTheBackupOnADepartedConnection() throws Exception {
        Player first = player(), quitting = player(), replacement = player();
        bukkit.when(Bukkit::getOnlinePlayers).thenReturn(List.of(first, quitting));
        for (Player p : List.of(first, quitting)) { blockReturn(p); engine.disconnect(p); }
        var id = quitting.getUniqueId();
        when(replacement.getUniqueId()).thenReturn(id);
        when(quitting.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(false, true);
        when(first.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenAnswer(call -> {
            engine.disconnect(quitting);
            bukkit.when(() -> Bukkit.getPlayer(id)).thenReturn(replacement);
            return true;
        });
        new GameCommands(plugin).admin(first, new String[] {"recover"});
        verify(quitting, never()).saveData();
        verify(replacement, never()).saveData();
        assertTrue(engine.recovery(id).isFile());
        engine.recover(replacement);
        verify(replacement).saveData();
        assertFalse(engine.pending(replacement));
    }

    @Test void oneRetryCannotMakeTheTickEndAnotherPlayersReplacementSession() {
        blockReturn(player());
        blockReturn(player());
        List<Session> pending = List.copyOf(engine.sessions.values());
        Player first = Bukkit.getPlayer(pending.getFirst().player);
        Player second = Bukkit.getPlayer(pending.getLast().player);
        when(second.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(true);
        when(first.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenAnswer(call -> {
            engine.recover(second);
            engine.join(second, arena, false);
            assertTrue(engine.active(engine.session(second)));
            return true;
        });
        engine.tick();
        assertTrue(engine.active(engine.session(second)));
        assertNotSame(pending.getLast(), engine.session(second));
        verify(second).saveData();
        assertTrue(engine.recovery(second.getUniqueId()).isFile());
    }

    @Test void aCancelledLoginRetryDoesNotRunOnANewConnectionLaterInTheSameTick() {
        Player first = player(), second = player(), reconnected = player();
        var disconnected = new AtomicReference<Player>();
        for (Player p : List.of(first, second)) {
            blockReturn(p);
            engine.disconnect(p);
            engine.recover(p);
            assertTrue(engine.pending(p));
            assertNull(engine.session(p));
            Player other = p == first ? second : first;
            when(p.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenAnswer(call -> {
                if (!disconnected.compareAndSet(null, other)) return false;
                engine.disconnect(other);
                var id = other.getUniqueId();
                when(reconnected.getUniqueId()).thenReturn(id);
                bukkit.when(() -> Bukkit.getPlayer(id)).thenReturn(reconnected);
                return true;
            });
        }
        engine.tick();
        assertNotNull(disconnected.get());
        verify(reconnected, never()).saveData();
        assertTrue(engine.pending(reconnected));
        engine.recover(reconnected);
        verify(reconnected).saveData();
        assertFalse(engine.pending(reconnected));
    }

    @Test void aDepartureDuringTheCountdownMessageDoesNotAbortTheScheduledTick() {
        arena.mode = Arena.Mode.KILLS;
        arena.minPlayers = 2;
        arena.lobby = arena.start;
        Player first = player(), leaving = player(), observer = player();
        engine.join(first, arena, false);
        engine.join(leaving, arena, false);
        engine.join(observer, arena, true);
        doAnswer(call -> { engine.leave(leaving); return null; }).when(first).sendActionBar(any(Component.class));
        engine.tick();
        assertEquals(Match.Phase.WAITING, engine.matches.get(arena.id).phase);
        verify(leaving, never()).sendActionBar(any(Component.class));
        verify(observer, never()).sendActionBar(any(Component.class));
        assertFalse(engine.pending(leaving));
    }

    @Test void soloTimeoutMessageCannotMakeTheTickCloseANewAttempt() {
        Player p = player();
        engine.join(p, arena, false);
        Session expired = engine.session(p);
        expired.previousElapsed = arena.duration * 1000L;
        doAnswer(call -> {
            engine.leave(p);
            engine.join(p, arena, false);
            return null;
        }).when(plugin).message(p, "Time is up.");
        engine.tick();
        assertNotSame(expired, engine.session(p));
        assertTrue(engine.active(engine.session(p)));
        verify(p).saveData();
    }
}
