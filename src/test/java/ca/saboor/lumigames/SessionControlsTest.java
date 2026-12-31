package ca.saboor.lumigames;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SessionControlsTest extends GameEngineFixture {
    private final Map<String, Runnable> actions = new HashMap<>();
    private Player actor;

    @BeforeEach void menus() {
        actor = player();
        plugin.commands = new GameCommands(plugin);
        plugin.menus = spy(new Menus(plugin));
        doAnswer(call -> {
            actions.clear();
            for (Menus.Button b : call.<List<Menus.Button>>getArgument(3)) actions.put(b.label(), b.action());
            return null;
        }).when(plugin.menus).show(eq(actor), anyString(), anyString(), anyList());
    }

    private void join() {
        engine.join(actor, arena, false);
        plugin.menus.home(actor, 0);
    }

    @Test void queuedLeaveAndRevertCannotAffectTheNextAttempt() {
        join();
        Runnable leave = actions.get("Leave game"), revert = actions.get("Return to checkpoint");
        engine.leave(actor);
        engine.join(actor, arena, false);
        Session replacement = engine.session(actor);
        clearInvocations(actor);
        revert.run();
        leave.run();
        assertSame(replacement, engine.session(actor));
        verify(actor, never()).teleport(any(Location.class), any(TeleportCause.class));
        verify(actor, never()).saveData();
    }

    @Test void oldRestartConfirmationCannotClearANewSessionsCheckpoint() {
        arena.checkpoints.put("one", new Location(world, 3, 65, 3));
        when(actor.performCommand("lumigames restart")).thenAnswer(call -> { plugin.commands.restart(actor); return true; });
        join();
        actions.get("Restart course").run();
        Runnable confirm = actions.get("Confirm");
        engine.leave(actor);
        engine.join(actor, arena, false);
        engine.checkpoint(actor, "one");
        confirm.run();
        assertEquals("one", engine.session(actor).checkpoint);
        assertEquals("one", store.checkpoint(actor.getUniqueId(), arena.id));
        verify(actor, never()).performCommand("lumigames restart");
    }

    private void joinTeamLobby() {
        arena.mode = Arena.Mode.KILLS;
        arena.minPlayers = 2;
        arena.teams = true;
        arena.lobby = arena.redSpawn = arena.start;
        arena.blueSpawn = new Location(world, 6, 65, 6);
        arena.kits.put("archer", new ItemStack[41]);
        join();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void queuedTeamAndKitChoicesRequireTheSameLobbySessionAndPlayPermission(boolean rejoin) {
        joinTeamLobby();
        Runnable blue = actions.get("Blue team"), leave = actions.get("Leave game");
        actions.get("Choose loadout").run();
        Runnable archer = actions.get("archer");
        if (rejoin) {
            engine.leave(actor);
            engine.join(actor, arena, false);
        } else when(actor.hasPermission("lumigames.play")).thenReturn(false);
        clearInvocations(actor.getInventory());
        blue.run();
        archer.run();
        assertEquals("red", engine.session(actor).team);
        assertEquals("default", engine.session(actor).kit);
        verify(actor.getInventory(), never()).clear();
        if (!rejoin) {
            leave.run();
            assertFalse(engine.pending(actor));
        }
    }

    @Test void currentLobbyCanChangeTeamsAndSelectAKit() {
        joinTeamLobby();
        actions.get("Blue team").run();
        assertEquals("blue", engine.session(actor).team);
        plugin.menus.home(actor, 0);
        actions.get("Choose loadout").run();
        actions.get("archer").run();
        assertEquals("archer", engine.session(actor).kit);
    }

    @Test void currentControlsStillWork() {
        join();
        clearInvocations(actor);
        actions.get("Return to checkpoint").run();
        verify(actor).teleport(arena.start, TeleportCause.PLUGIN);
        actions.get("Leave game").run();
        assertFalse(engine.pending(actor));
        verify(actor).saveData();
    }
}
