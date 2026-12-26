package ca.saboor.lumigames;

import com.destroystokyo.paper.event.player.PlayerLaunchProjectileEvent;
import java.util.HashMap;
import java.util.UUID;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.*;
import org.bukkit.event.entity.EntityShootBowEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.junit.jupiter.api.*;
import static org.mockito.Mockito.*;

class InfiniteAmmoTest {
    final Player player = mock(Player.class);
    final PlayerInventory inventory = mock(PlayerInventory.class);
    final Arena arena = new Arena("archery", Arena.Mode.SOLO);
    final Arrow arrow = mock(Arrow.class);
    final EntityShootBowEvent shot = mock(EntityShootBowEvent.class);
    final ItemStack ammo = mock(ItemStack.class), refund = mock(ItemStack.class), offHand = mock(ItemStack.class);
    GameListener listener;
    Session session;

    @BeforeEach void setup() {
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        when(player.getInventory()).thenReturn(inventory);
        when(inventory.getItemInOffHand()).thenReturn(offHand);
        Lumigames plugin = mock(Lumigames.class);
        plugin.engine = new GameEngine(plugin, new Store(plugin));
        listener = new GameListener(plugin);
        arena.infiniteAmmo = true; arena.exit = new Location(null, 0, 70, 0);
        session = new Session(player.getUniqueId(), arena, mock(PlayerSnapshot.class));
        plugin.engine.sessions.put(session.player, session);
        when(arrow.getPickupStatus()).thenReturn(AbstractArrow.PickupStatus.ALLOWED);
        ItemStack bow = mock(ItemStack.class); when(bow.getType()).thenReturn(Material.BOW);
        when(shot.getEntity()).thenReturn(player); when(shot.getProjectile()).thenReturn(arrow);
        when(shot.getBow()).thenReturn(bow); when(shot.getConsumable()).thenReturn(ammo);
        when(ammo.asOne()).thenReturn(refund);
    }
    @Test void consumedArrowReturnsOnceWithMetadataAndCannotBePickedUpAgain() {
        listener.bow(shot);
        verify(inventory).addItem(refund);
        verify(arrow).setPickupStatus(AbstractArrow.PickupStatus.DISALLOWED);
    }
    @Test void infinityAndCrossbowShotsDoNotGrantExtraArrows() {
        when(arrow.getPickupStatus()).thenReturn(AbstractArrow.PickupStatus.CREATIVE_ONLY);
        listener.bow(shot);
        when(arrow.getPickupStatus()).thenReturn(AbstractArrow.PickupStatus.ALLOWED);
        when(shot.getBow().getType()).thenReturn(Material.CROSSBOW); listener.bow(shot);
        verifyNoInteractions(inventory);
    }
    @Test void lastOffHandArrowReturnsEvenWithFullStorage() {
        var leftovers = new HashMap<Integer, ItemStack>(); leftovers.put(0, refund);
        when(inventory.addItem(refund)).thenReturn(leftovers); when(offHand.isEmpty()).thenReturn(true);
        listener.bow(shot);
        verify(inventory).setItemInOffHand(refund);
    }
    @Test void matchingOffHandStackIsRefilledBeforeUsingStorage() {
        when(offHand.isSimilar(ammo)).thenReturn(true); when(offHand.getAmount()).thenReturn(5);
        when(offHand.getMaxStackSize()).thenReturn(64); when(offHand.asQuantity(6)).thenReturn(refund);
        listener.bow(shot);
        verify(inventory).setItemInOffHand(refund);
        verify(inventory, never()).addItem(any(ItemStack.class));
    }
    @Test void disabledSettingAndInactivePlayersKeepNormalArrowBehavior() {
        arena.infiniteAmmo = false; listener.bow(shot);
        arena.infiniteAmmo = true; session.spectator = true; listener.bow(shot);
        session.spectator = false; session.restoring = true; listener.bow(shot);
        verifyNoInteractions(inventory); verify(arrow, never()).setPickupStatus(any());
    }
    @Test void onlyActiveInfiniteThrowsKeepTheirOriginalSnowballsAndEggs() {
        var event = mock(PlayerLaunchProjectileEvent.class); when(event.getPlayer()).thenReturn(player);
        when(event.getProjectile()).thenReturn(mock(Snowball.class)); listener.throwAmmo(event);
        when(event.getProjectile()).thenReturn(mock(Egg.class)); listener.throwAmmo(event);
        when(event.getProjectile()).thenReturn(mock(EnderPearl.class)); listener.throwAmmo(event);
        when(event.getProjectile()).thenReturn(mock(Egg.class));
        arena.infiniteAmmo = false; listener.throwAmmo(event);
        arena.infiniteAmmo = true; session.spectator = true; listener.throwAmmo(event);
        verify(event, times(2)).setShouldConsume(false);
        verifyNoInteractions(inventory);
    }
}
