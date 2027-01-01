package ca.saboor.lumigames;

import com.destroystokyo.paper.event.player.PlayerLaunchProjectileEvent;
import java.util.*;
import org.bukkit.*;
import org.bukkit.block.*;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.*;
import org.bukkit.event.world.PortalCreateEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.persistence.PersistentDataType;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;

final class GameListener implements Listener {
    private static final NamespacedKey PROJECTILE_SESSION = new NamespacedKey("lumigames", "session");
    static final NamespacedKey PROJECTILE_ARENA = new NamespacedKey("lumigames", "arena");
    private record Death(Session victim, Player killer, Session attacker) {}
    private final Map<PlayerDeathEvent, Death> deaths = new IdentityHashMap<>();
    private String finishName;
    private Material finishMaterial;
    final Lumigames plugin;
    final GameEngine engine;
    private record BowShot(Session session, AbstractArrow arrow, org.bukkit.inventory.ItemStack refund) {}
    private final Map<EntityShootBowEvent, BowShot> shots = new IdentityHashMap<>();
    GameListener(Lumigames plugin) { this.plugin = plugin; engine = plugin.engine; }
    Arena arena(Location l) { return plugin.store.arenaAt(l); }
    boolean sameBlock(Location a, Location b) {
        return a != null && b != null && Objects.equals(a.getWorld(), b.getWorld()) && a.getBlockX() == b.getBlockX() && a.getBlockY() == b.getBlockY() && a.getBlockZ() == b.getBlockZ();
    }
    boolean near(Location a, Location b) { return a != null && b != null && Objects.equals(a.getWorld(), b.getWorld()) && a.distanceSquared(b) < 3; }
    private void nextTick(Player p, Runnable action) {
        Session expected = engine.session(p);
        plugin.sync(() -> {
            // A reconnect can reuse the UUID, and a new game can reuse the same Player.
            if (Bukkit.getPlayer(p.getUniqueId()) == p && engine.session(p) == expected) action.run();
        });
    }
    @EventHandler public void join(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        nextTick(p, () -> engine.recover(p));
    }
    @EventHandler public void quit(PlayerQuitEvent e) { plugin.menus.views.remove(e.getPlayer().getUniqueId()); engine.disconnect(e.getPlayer()); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void teleport(PlayerTeleportEvent e) {
        Player p = e.getPlayer();
        if (engine.internalTeleport.contains(p.getUniqueId())) return;
        if (engine.pending(p)) { e.setCancelled(true); nextTick(p, () -> engine.leave(p)); }
        else if (e.getTo() != null && arena(e.getTo()) != null && !p.hasPermission("lumigames.admin")) e.setCancelled(true);
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void move(PlayerMoveEvent e) {
        if (e.getTo() == null || e.getFrom().getX() == e.getTo().getX() && e.getFrom().getY() == e.getTo().getY() && e.getFrom().getZ() == e.getTo().getZ()) return;
        Player p = e.getPlayer(); Session s = engine.session(p);
        if (s == null) {
            if (engine.pending(p)) { e.setTo(e.getFrom()); return; }
            Arena a = arena(e.getTo()); if (a != null && !a.inside(e.getFrom()) && !p.hasPermission("lumigames.admin")) e.setTo(e.getFrom());
            return;
        }
        if (s.restoring) { e.setTo(e.getFrom()); return; }
        if (!s.arena.inside(e.getTo())) {
            if (engine.active(s) && s.arena.elimination()) {
                e.setTo(e.getFrom()); p.setHealth(0);
            } else { e.setTo(engine.spawn(s)); p.setFallDistance(0); }
            return;
        }
        if (!engine.active(s)) return;
        if (s.arena.mode == Arena.Mode.CTF) { flag(p, s, e.getTo()); return; }
        if (s.arena.mode != Arena.Mode.SOLO && s.arena.mode != Arena.Mode.RACE) return;
        Material feet = e.getTo().getBlock().getType();
        Arena.CheckpointPlate linked = Arena.pressurePlate(feet) ? s.arena.checkpointAt(e.getTo()) : null;
        if (linked != null && (s.arena.checkpointPlates.containsKey(linked.id())
            || feet == Material.matchMaterial(plugin.getConfig().getString("checkpoint-material", "LIGHT_WEIGHTED_PRESSURE_PLATE")))) {
            engine.checkpoint(p, linked.id(), linked.spawn());
            return;
        }
        // Paper normalizes names with regular expressions. Resolve only when the setting changes.
        String configured = plugin.getConfig().getString("finish-material", "HEAVY_WEIGHTED_PRESSURE_PLATE");
        if (!configured.equals(finishName)) {
            finishName = configured;
            finishMaterial = Material.matchMaterial(configured);
        }
        if (feet == finishMaterial) engine.finish(p);
    }
    void flag(Player p, Session s, Location location) {
        Location own = s.team.equals("red") ? s.arena.redFlag : s.arena.blueFlag;
        Location enemy = s.team.equals("red") ? s.arena.blueFlag : s.arena.redFlag;
        Match m = engine.match(s.arena);
        if (!s.carryingFlag && near(location, enemy)) {
            boolean taken = engine.players(m).stream().anyMatch(other -> other.team.equals(s.team) && other.carryingFlag);
            if (!taken) { s.carryingFlag = true; plugin.message(p, "Enemy flag captured! Return to your flag."); }
        } else if (s.carryingFlag && near(location, own)) {
            boolean ownStolen = engine.players(m).stream().anyMatch(other -> !other.team.equals(s.team) && other.carryingFlag);
            if (!ownStolen) { s.carryingFlag = false; engine.score(s, 1); plugin.message(p, "Flag delivered!"); }
        }
    }
    Player attacker(Entity entity) {
        if (entity instanceof Player p) return p;
        if (entity instanceof Projectile projectile && projectile.getShooter() instanceof Player p) return p;
        if (entity instanceof Tameable pet && pet.getOwner() instanceof Player p) return p;
        if (entity instanceof TNTPrimed tnt && tnt.getSource() instanceof Player p) return p;
        return null;
    }
    private boolean validProjectile(Projectile shot, Session attacker, Session victim) {
        var data = shot.getPersistentDataContainer();
        String origin = data.get(PROJECTILE_ARENA, PersistentDataType.STRING);
        if (victim == null) return origin == null;
        // The shooter can leave and rejoin the same arena before the projectile lands.
        return victim.arena.id.equals(origin) && attacker != null
            && attacker.sessionId.equals(data.get(PROJECTILE_SESSION, PersistentDataType.STRING));
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void damage(EntityDamageEvent e) {
        if (!(e.getEntity() instanceof Player p)) return;
        Session victim = engine.session(p);
        Player killer = e instanceof EntityDamageByEntityEvent by ? attacker(by.getDamager()) : null;
        Session attacker = killer == null ? null : engine.session(killer);
        if (e instanceof EntityDamageByEntityEvent hit && hit.getDamager() instanceof Projectile projectile
            && !validProjectile(projectile, attacker, victim)) {
            e.setCancelled(true); return;
        }
        if (victim == null) {
            if (engine.pending(p) || killer != null && engine.pending(killer)) e.setCancelled(true);
            return;
        }
        if (!engine.active(victim)) { e.setCancelled(true); return; }
        if (e instanceof EntityDamageByEntityEvent) {
            if (!engine.active(attacker) || attacker.arena != victim.arena || !victim.arena.pvp || victim.arena.teams && victim.team.equals(attacker.team)) { e.setCancelled(true); return; }
            if (victim.arena.paintball && e instanceof EntityDamageByEntityEvent hit && (hit.getDamager() instanceof Snowball || hit.getDamager() instanceof Egg)) e.setDamage(1000);
        }
    }
    @EventHandler(priority = EventPriority.LOWEST)
    public void captureDeath(PlayerDeathEvent e) {
        // A listener can restart the arena before this event finishes.
        Player p = e.getEntity();
        if (!engine.pending(p)) return;
        Session victim = engine.session(p);
        // Waiting players, spectators and pending restores need only drop protection.
        if (!engine.active(victim)) victim = null;
        Player killer = victim == null ? null : p.getKiller();
        deaths.put(e, new Death(victim, killer, killer == null ? null : engine.session(killer)));
    }
    @EventHandler(priority = EventPriority.HIGHEST)
    public void death(PlayerDeathEvent e) {
        if (!deaths.containsKey(e)) return;
        // Protect temporary gear even if another listener later reverses a cancellation.
        e.getDrops().clear(); e.setDroppedExp(0); e.setKeepInventory(true); e.setKeepLevel(true);
    }
    @EventHandler(priority = EventPriority.MONITOR)
    public void resolveDeath(PlayerDeathEvent e) {
        // Observe the final decision, including cancellations. Either player may have rejoined.
        Death death = deaths.remove(e);
        if (death == null || death.victim() == null || e.isCancelled() || engine.session(e.getEntity()) != death.victim()) return;
        Player killer = death.killer();
        if (killer != null && engine.session(killer) != death.attacker()) killer = null;
        engine.died(e.getEntity(), killer);
    }
    @EventHandler(priority = EventPriority.HIGHEST)
    public void respawn(PlayerRespawnEvent e) {
        Player p = e.getPlayer(); Session s = engine.session(p);
        boolean lobby = engine.inLobby(s);
        if (s != null && !s.recoveryReadFailed) {
            Location l = s.restoring ? s.recovery.destination() : engine.spawn(s);
            if (l != null && l.isWorldLoaded()) e.setRespawnLocation(l);
        }
        nextTick(p, () -> {
            if (s == null || s.restoring) engine.recover(p);
            // A round starting after a lobby respawn has already supplied a fresh kit.
            else if (!p.isDead() && (!lobby || engine.inLobby(s))) engine.prepare(p, s);
        });
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void command(PlayerCommandPreprocessEvent e) {
        if (!engine.pending(e.getPlayer())) return;
        String first = e.getMessage().substring(1).split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
        String command = first.contains(":") ? first.substring(first.indexOf(':') + 1) : first;
        if (Set.of("lg", "lumigames", "minigame", "mg").contains(command) || plugin.getConfig().getStringList("allowed-commands").contains(command)) return;
        e.setCancelled(true); plugin.error(e.getPlayer(), "Use /lg leave before using other commands.");
    }
    private boolean canBuildOutsideGame(Player p, Arena a) {
        // A login may still have a temporary kit even though the old session is gone.
        return !engine.pending(p) && (a == null || p.hasPermission("lumigames.admin") && !engine.matches.containsKey(a.id));
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void breakBlock(BlockBreakEvent e) {
        Arena a = arena(e.getBlock().getLocation()); Session s = engine.session(e.getPlayer());
        if (s == null) { if (!canBuildOutsideGame(e.getPlayer(), a)) e.setCancelled(true); return; }
        if (!engine.active(s) || s.arena != a || !a.breakBlocks || e.getBlock().getState() instanceof TileState
            || a.mode == Arena.Mode.SPLEEF && e.getBlock().getType() != Material.SNOW_BLOCK
            || !engine.record(e.getBlock(), a)) { e.setCancelled(true); return; }
        e.setDropItems(false); e.setExpToDrop(0);
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void place(BlockPlaceEvent e) {
        Arena a = arena(e.getBlock().getLocation()); Session s = engine.session(e.getPlayer());
        if (s == null) { if (!canBuildOutsideGame(e.getPlayer(), a)) e.setCancelled(true); return; }
        // Restrict placed blocks to simple solid blocks; no fluids, containers, gravity or redstone physics.
        Material t = e.getBlock().getType();
        if (e instanceof BlockMultiPlaceEvent || !engine.active(s) || s.arena != a || !a.placeBlocks || !Set.of(Material.STONE, Material.COBBLESTONE, Material.DIRT, Material.OAK_PLANKS, Material.WHITE_WOOL).contains(t)) { e.setCancelled(true); return; }
        // BlockPlaceEvent sees the placed block; log the replaced state instead.
        BlockState old = e.getBlockReplacedState();
        if (!plugin.recordReplacement(e.getBlock(), old, a)) e.setCancelled(true);
    }
    // Air clicks can deny block use while still allowing item use. Check the two results separately.
    @EventHandler(priority = EventPriority.HIGHEST)
    public void interact(PlayerInteractEvent e) {
        Player p = e.getPlayer(); Session s = engine.session(p); Block block = e.getClickedBlock();
        boolean useBlock = block != null && e.useInteractedBlock() != Event.Result.DENY;
        if (e.getAction() == Action.PHYSICAL) {
            if (!useBlock) return;
            if (block.getType() == Material.FARMLAND && (engine.pending(p) || arena(block.getLocation()) != null)) e.setCancelled(true);
            if (engine.active(s) && Arena.pressurePlate(block.getType())) {
                Arena.CheckpointPlate link = s.arena.checkpointAt(block.getLocation());
                Material configured = Material.matchMaterial(plugin.getConfig().getString("checkpoint-material", "LIGHT_WEIGHTED_PRESSURE_PLATE"));
                if (link != null && (s.arena.checkpointPlates.containsKey(link.id()) || block.getType() == configured)) engine.checkpoint(p, link.id(), link.spawn());
            }
            return;
        }
        boolean rightClick = useBlock && e.getAction() == Action.RIGHT_CLICK_BLOCK;
        if (rightClick && block.getState() instanceof Sign sign) {
            String marker = plain(sign.line(0));
            if (marker.equalsIgnoreCase("[Lumigames]") || marker.equalsIgnoreCase("[Minigame]")) {
                e.setCancelled(true);
                if (e.getHand() == EquipmentSlot.HAND) useSign(p, sign);
                return;
            }
        }
        if (s != null || engine.pending(p)) {
            if (s == null || s.restoring) { e.setCancelled(true); return; }
            if (rightClick && e.getHand() == EquipmentSlot.HAND && engine.active(s) && s.arena.mode == Arena.Mode.TREASURE) {
                for (int i = 0; i < s.arena.treasures.size(); i++) if (sameBlock(block.getLocation(), s.arena.treasures.get(i)) && s.treasures.add(i)) {
                    plugin.message(p, "Treasure found! " + s.treasures.size() + "/" + Math.min(s.arena.target, s.arena.treasures.size()));
                    if (s.treasures.size() >= Math.min(s.arena.target, s.arena.treasures.size())) engine.win(s);
                }
            }
            if (block != null && (block.getState() instanceof TileState || block.getType().isInteractable()) && !block.getType().name().endsWith("PRESSURE_PLATE")) e.setCancelled(true);
            if (e.getItem() != null) {
                Material item = e.getItem().getType();
                boolean throwable = (item == Material.SNOWBALL || item == Material.EGG) && engine.active(s);
                if (!throwable && item != Material.BOW && item != Material.CROSSBOW && !item.isBlock() && !item.isEdible()) e.setUseItemInHand(Event.Result.DENY);
            }
        } else if (block != null && arena(block.getLocation()) != null && !p.hasPermission("lumigames.admin")) e.setCancelled(true);
    }
    String plain(Component c) { return PlainTextComponentSerializer.plainText().serialize(c); }
    void useSign(Player p, Sign sign) {
        try { activateSign(p, sign); }
        catch (IllegalArgumentException e) { plugin.error(p, e.getMessage()); }
    }
    private void activateSign(Player p, Sign sign) {
        String action = plain(sign.line(1)).toLowerCase(Locale.ROOT), id = plain(sign.line(2));
        Arena a = plugin.store.arenas.get(id); Session s = engine.session(p);
        if (action.equals("leave") || action.equals("quit")) { engine.leave(p); return; }
        if (!p.hasPermission("lumigames.play")) { plugin.error(p, "You cannot play minigames."); return; }
        if (a == null) { plugin.error(p, "Unknown arena on this sign."); return; }
        if (action.equals("join")) { engine.join(p, a, false); return; }
        if (action.equals("spectate")) { engine.join(p, a, true); return; }
        if (s == null || s.arena != a || s.restoring) return;
        switch (action) {
            case "checkpoint" -> engine.checkpoint(p, plain(sign.line(3)));
            case "finish" -> engine.finish(p);
            case "revert" -> engine.revert(p);
            case "loadout" -> plugin.commands.loadout(p, s.kit);
            case "team" -> plugin.commands.team(p, plain(sign.line(3)));
            case "score" -> { if (a.mode == Arena.Mode.CUSTOM && engine.active(s) && s.scoredSigns.add(sign.getLocation())) engine.score(s, 1); }
            default -> plugin.menus.detail(p, a);
        }
    }
    @EventHandler(ignoreCancelled = true) public void sign(SignChangeEvent e) {
        String first = plain(Objects.requireNonNullElse(e.line(0), Component.empty()));
        if ((first.equalsIgnoreCase("[Lumigames]") || first.equalsIgnoreCase("[Minigame]")) && !e.getPlayer().hasPermission("lumigames.admin")) e.setCancelled(true);
    }
    @EventHandler(ignoreCancelled = true) public void drop(PlayerDropItemEvent e) { if (engine.pending(e.getPlayer())) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void pickup(EntityPickupItemEvent e) { if (e.getEntity() instanceof Player p && engine.pending(p)) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void pickupArrow(PlayerPickupArrowEvent e) {
        // A fired arrow can outlive the session that supplied it.
        if (e.getArrow().getPersistentDataContainer().has(PROJECTILE_ARENA) || engine.pending(e.getPlayer())) e.setCancelled(true);
    }
    @EventHandler(ignoreCancelled = true) public void hunger(FoodLevelChangeEvent e) { if (e.getEntity() instanceof Player p && engine.pending(p)) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void inventory(InventoryOpenEvent e) { if (e.getPlayer() instanceof Player p && engine.pending(p) && e.getInventory().getType() != InventoryType.CRAFTING) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void click(InventoryClickEvent e) { if (e.getWhoClicked() instanceof Player p && engine.pending(p) && (e.getSlotType() == InventoryType.SlotType.CRAFTING || e.getSlotType() == InventoryType.SlotType.RESULT)) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void drag(InventoryDragEvent e) { if (e.getWhoClicked() instanceof Player p && engine.pending(p)) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void bucket(PlayerBucketEmptyEvent e) { if (engine.pending(e.getPlayer()) || arena(e.getBlock().getLocation()) != null) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void bucketFill(PlayerBucketFillEvent e) { if (engine.pending(e.getPlayer()) || arena(e.getBlock().getLocation()) != null) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void portal(PlayerPortalEvent e) { teleport(e); }
    @EventHandler(ignoreCancelled = true) public void entityInteract(PlayerInteractEntityEvent e) { if (engine.pending(e.getPlayer()) || arena(e.getRightClicked().getLocation()) != null) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void armorStand(PlayerArmorStandManipulateEvent e) { if (engine.pending(e.getPlayer()) || arena(e.getRightClicked().getLocation()) != null) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void entityDamage(EntityDamageByEntityEvent e) {
        if (e.getEntity() instanceof Player) return;
        Player p = attacker(e.getDamager());
        if (arena(e.getEntity().getLocation()) != null || p != null && engine.pending(p)
            || e.getDamager() instanceof Projectile shot && shot.getPersistentDataContainer().has(PROJECTILE_ARENA)) e.setCancelled(true);
    }
    @EventHandler(ignoreCancelled = true) public void projectile(ProjectileLaunchEvent e) {
        if (!(e.getEntity().getShooter() instanceof Player p) || !engine.pending(p)) return;
        Session s = engine.session(p);
        if (!engine.active(s)) { e.setCancelled(true); return; }
        e.getEntity().getPersistentDataContainer().set(PROJECTILE_SESSION, PersistentDataType.STRING, s.sessionId);
        e.getEntity().getPersistentDataContainer().set(PROJECTILE_ARENA, org.bukkit.persistence.PersistentDataType.STRING, s.arena.id);
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void throwAmmo(PlayerLaunchProjectileEvent e) {
        if (!(e.getProjectile() instanceof Snowball || e.getProjectile() instanceof Egg)) return;
        Session s = engine.session(e.getPlayer());
        if (engine.active(s) && s.arena.infiniteAmmo) e.setShouldConsume(false);
    }
    @EventHandler(ignoreCancelled = true) public void splash(PotionSplashEvent e) { for (LivingEntity entity : e.getAffectedEntities()) if (entity instanceof Player p && engine.pending(p)) e.setIntensity(entity, 0); }
    @EventHandler(priority = EventPriority.HIGHEST)
    public void eggHatch(com.destroystokyo.paper.event.entity.ThrownEggHatchEvent e) {
        if (e.getEgg().getPersistentDataContainer().has(PROJECTILE_ARENA)) e.setHatching(false);
    }
    @EventHandler(ignoreCancelled = true) public void cloud(AreaEffectCloudApplyEvent e) { e.getAffectedEntities().removeIf(entity -> entity instanceof Player p && engine.pending(p)); }
    // Paper has drawn the ammo already. Capture the original pickup rule before other listeners change it.
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void drawBow(EntityShootBowEvent e) {
        if (!(e.getEntity() instanceof Player p) || !(e.getProjectile() instanceof AbstractArrow arrow)) return;
        Session s = engine.session(p);
        if (!engine.active(s) || !s.arena.infiniteAmmo || e.getBow() == null || e.getBow().getType() != Material.BOW) return;
        var ammo = e.getConsumable();
        if (ammo == null || ammo.isEmpty()) return;
        boolean paid = arrow.getPickupStatus() == AbstractArrow.PickupStatus.ALLOWED;
        shots.put(e, new BowShot(s, arrow, paid ? ammo.asOne() : null));
    }
    @EventHandler(priority = EventPriority.HIGHEST)
    public void bow(EntityShootBowEvent e) {
        BowShot shot = shots.remove(e);
        if (shot == null || e.isCancelled() || e.getProjectile() != shot.arrow() || !(e.getEntity() instanceof Player p)) return;
        if (engine.session(p) != shot.session() || !engine.active(shot.session()) || !shot.session().arena.infiniteAmmo) return;
        if (shot.arrow().getPickupStatus() == AbstractArrow.PickupStatus.ALLOWED)
            shot.arrow().setPickupStatus(AbstractArrow.PickupStatus.DISALLOWED);
        var ammo = shot.refund();
        if (ammo == null) return;
        var inventory = p.getInventory();
        var offHand = inventory.getItemInOffHand();
        if (offHand.isSimilar(ammo) && offHand.getAmount() < offHand.getMaxStackSize()) {
            inventory.setItemInOffHand(offHand.asQuantity(offHand.getAmount() + 1));
            return;
        }
        var leftover = inventory.addItem(ammo);
        if (!leftover.isEmpty() && offHand.isEmpty()) inventory.setItemInOffHand(leftover.get(0));
    }
    @EventHandler(ignoreCancelled = true) public void explode(EntityExplodeEvent e) { e.blockList().removeIf(b -> arena(b.getLocation()) != null); }
    @EventHandler(ignoreCancelled = true) public void blockExplode(BlockExplodeEvent e) { e.blockList().removeIf(b -> arena(b.getLocation()) != null); }
    @EventHandler(ignoreCancelled = true) public void fluid(BlockFromToEvent e) { if (arena(e.getBlock().getLocation()) != null || arena(e.getToBlock().getLocation()) != null) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void spread(BlockSpreadEvent e) { if (arena(e.getBlock().getLocation()) != null) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void grow(BlockGrowEvent e) { if (arena(e.getBlock().getLocation()) != null) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void form(BlockFormEvent e) { if (arena(e.getBlock().getLocation()) != null) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void fade(BlockFadeEvent e) { if (arena(e.getBlock().getLocation()) != null) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void structure(org.bukkit.event.world.StructureGrowEvent e) { if (e.getBlocks().stream().anyMatch(b -> arena(b.getLocation()) != null)) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void fertilize(BlockFertilizeEvent e) { if (e.getBlocks().stream().anyMatch(b -> arena(b.getLocation()) != null)) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void harvest(PlayerHarvestBlockEvent e) { if (engine.pending(e.getPlayer()) || arena(e.getHarvestedBlock().getLocation()) != null) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void entityPhysical(EntityInteractEvent e) { if (arena(e.getBlock().getLocation()) != null) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void burn(BlockBurnEvent e) { if (arena(e.getBlock().getLocation()) != null) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void ignite(BlockIgniteEvent e) { if (arena(e.getBlock().getLocation()) != null) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void physics(BlockPhysicsEvent e) { if (arena(e.getBlock().getLocation()) != null) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void entityBlock(EntityChangeBlockEvent e) { if (arena(e.getBlock().getLocation()) != null) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void piston(BlockPistonExtendEvent e) { if (arena(e.getBlock().getLocation()) != null || e.getBlocks().stream().anyMatch(b -> arena(b.getLocation()) != null || arena(b.getRelative(e.getDirection()).getLocation()) != null)) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void retract(BlockPistonRetractEvent e) { if (arena(e.getBlock().getLocation()) != null || e.getBlocks().stream().anyMatch(b -> arena(b.getLocation()) != null || arena(b.getRelative(e.getDirection()).getLocation()) != null)) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void portalCreate(PortalCreateEvent e) { if (e.getBlocks().stream().anyMatch(b -> arena(b.getLocation()) != null)) e.setCancelled(true); }
}
