package ca.saboor.lumigames;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RecoveryIsolationTest extends GameEngineFixture {
    private Player returning;
    private GameListener listener;

    @BeforeEach void blockedLogin() {
        returning = player();
        engine.join(returning, arena, false);
        when(returning.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(false);
        engine.disconnect(returning);
        engine.recover(returning);
        assertNull(engine.session(returning));
        assertTrue(engine.pending(returning));
        assertTrue(engine.matches.isEmpty());
        listener = new GameListener(plugin);
    }

    private void finishRecovery() {
        when(returning.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(true);
        engine.tick();
        assertFalse(engine.pending(returning));
        verify(returning).saveData();
    }

    private EntityDamageByEntityEvent attack(Player attacker, Player target) {
        EntityDamageByEntityEvent hit = mock(EntityDamageByEntityEvent.class);
        when(hit.getEntity()).thenReturn(target);
        when(hit.getDamager()).thenReturn(attacker);
        listener.damage(hit);
        return hit;
    }

    @Test void loginWithTemporaryGearCannotDamageOutsidersOrTakeDamage() {
        Player outsider = player();
        verify(attack(returning, outsider)).setCancelled(true);
        verify(attack(outsider, returning)).setCancelled(true);
        finishRecovery();
        verify(attack(returning, outsider), never()).setCancelled(true);
        verify(attack(outsider, returning), never()).setCancelled(true);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void blockBreakingWaitsForRecoveryEvenOutsideArenasOrWithAdminPermission(boolean inside) {
        BlockBreakEvent event = mock(BlockBreakEvent.class);
        when(event.getPlayer()).thenReturn(returning);
        Block block = block(inside);
        when(event.getBlock()).thenReturn(block);
        listener.breakBlock(event);
        verify(event).setCancelled(true);
        finishRecovery();
        clearInvocations(event);
        listener.breakBlock(event);
        verify(event, never()).setCancelled(true);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void blockPlacementWaitsForRecoveryEvenOutsideArenasOrWithAdminPermission(boolean inside) {
        BlockPlaceEvent event = mock(BlockPlaceEvent.class);
        when(event.getPlayer()).thenReturn(returning);
        Block block = block(inside);
        when(event.getBlock()).thenReturn(block);
        listener.place(event);
        verify(event).setCancelled(true);
        finishRecovery();
        clearInvocations(event);
        listener.place(event);
        verify(event, never()).setCancelled(true);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void successfulRecoveryDoesNotOpenProtectedArenaBlocks(boolean admin) {
        finishRecovery();
        Block block = block(true);
        when(returning.hasPermission("lumigames.admin")).thenReturn(admin);
        if (admin) engine.join(player(), arena, false);
        BlockBreakEvent breaking = mock(BlockBreakEvent.class);
        when(breaking.getPlayer()).thenReturn(returning);
        when(breaking.getBlock()).thenReturn(block);
        listener.breakBlock(breaking);
        verify(breaking).setCancelled(true);
        BlockPlaceEvent placing = mock(BlockPlaceEvent.class);
        when(placing.getPlayer()).thenReturn(returning);
        when(placing.getBlock()).thenReturn(block);
        listener.place(placing);
        verify(placing).setCancelled(true);
    }

    private Block block(boolean inside) {
        when(returning.hasPermission("lumigames.admin")).thenReturn(inside);
        Block block = mock(Block.class);
        Location location = inside ? arena.start : returning.getLocation();
        when(block.getLocation()).thenReturn(location);
        when(block.getType()).thenReturn(Material.STONE);
        return block;
    }
}
