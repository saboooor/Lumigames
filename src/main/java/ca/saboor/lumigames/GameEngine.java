package ca.saboor.lumigames;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.title.Title;

final class GameEngine {
    private record PendingWin(Arena arena, long finishTime, List<String> rewards) {}
    private final Map<UUID, PendingWin> disconnectedWins = new HashMap<>();
    final Lumigames plugin;
    final Store store;
    private final Set<UUID> closingInventories = new HashSet<>();
    final Map<UUID, Session> sessions = new HashMap<>();
    private final Set<UUID> noRecoveryFile = new HashSet<>();
    final Map<String, Match> matches = new HashMap<>();
    final Map<String, BlockJournal> journals = new HashMap<>();
    private final Set<UUID> restoresInProgress = new HashSet<>();
    final Set<UUID> internalTeleport = new HashSet<>();
    private record LoginRecovery(PlayerSnapshot snapshot, Location destination, BasicFileAttributes source) {
        boolean matches(File file) throws IOException {
            var current = Files.readAttributes(file.toPath(), BasicFileAttributes.class);
            return Objects.equals(source.fileKey(), current.fileKey()) && source.size() == current.size()
                && source.lastModifiedTime().equals(current.lastModifiedTime());
        }
    }
    private final Map<UUID, LoginRecovery> loginRetries = new HashMap<>();
    GameEngine(Lumigames plugin, Store store) { this.plugin = plugin; this.store = store; }
    File recovery(UUID id) { return store.file("recovery/" + id + ".yml"); }
    Session session(Player p) { return sessions.get(p.getUniqueId()); }
    Match match(Arena a) { return matches.computeIfAbsent(a.id, ignored -> new Match(a)); }
    boolean running(Session s) { return s != null && !s.restoring && (s.arena.solo() || match(s.arena).phase == Match.Phase.RUNNING); }
    boolean active(Session s) { return running(s) && !s.spectator && !s.eliminated; }
    boolean teleport(Player p, Location l) {
        if (l == null || l.getWorld() == null) return false;
        internalTeleport.add(p.getUniqueId());
        try { return p.teleport(l, TeleportCause.PLUGIN); }
        finally { internalTeleport.remove(p.getUniqueId()); }
    }
    void journal(Session s) throws IOException {
        disconnectedWins.remove(s.player);
        var yaml = new YamlConfiguration();
        yaml.set("arena", s.arena.id); yaml.set("return", s.returnLocation); s.snapshot.save(yaml.createSection("snapshot"));
        DataFiles.save(yaml, recovery(s.player));
        noRecoveryFile.remove(s.player);
    }
    void join(Player p, Arena a, boolean spectate) {
        if (closingInventories.contains(p.getUniqueId())) return;
        if (!p.hasPermission("lumigames.play")) { plugin.error(p, "You cannot join minigames."); return; }
        if (a.requirePermission && !p.hasPermission("lumigames.arena." + a.id)) { plugin.error(p, "You cannot enter this arena."); return; }
        if (spectate && !p.hasPermission("lumigames.spectate")) { plugin.error(p, "You cannot spectate."); return; }
        noRecoveryFile.remove(p.getUniqueId());
        if (session(p) != null || recovery(p.getUniqueId()).exists()) { plugin.error(p, "Leave your current game or finish recovery first."); return; }
        if (p.isDead() || p.isInsideVehicle() || !p.getPassengers().isEmpty()) { plugin.error(p, "Respawn and leave your vehicle before joining."); return; }
        if (!a.enabled || !a.problems().isEmpty()) { plugin.error(p, "This arena is unavailable or needs setup."); return; }
        Match current = matches.get(a.id);
        if (current != null && current.phase == Match.Phase.ENDING) { plugin.error(p, "This match is ending. Please try again."); return; }
        if (journals.containsKey(a.id) && journals.get(a.id).pending() && !matches.containsKey(a.id)) { plugin.error(p, "Arena rollback is pending. Ask an administrator to load its world and recover it."); return; }
        Match existing = matches.get(a.id);
        if (!spectate && existing != null && (players(existing).size() >= a.maxPlayers || !a.solo() && existing.phase == Match.Phase.RUNNING && !a.lateJoin)) { plugin.error(p, "This match is full or already running."); return; }
        if (spectate && a.solo()) { plugin.error(p, "This arena does not support spectators."); return; }
        if (!closeForEntry(p, a, spectate)) {
            Match unused = matches.get(a.id);
            if (unused != null && unused.players.isEmpty()) cleanup(unused);
            return;
        }
        Session s = new Session(p.getUniqueId(), a, PlayerSnapshot.capture(p)); s.spectator = spectate;
        if (a.mode == Arena.Mode.SOLO) { s.checkpoint = store.checkpoint(s.player, a.id);
            long elapsed = store.elapsed(s.player, a.id);
            if (s.checkpoint != null && a.checkpoints.containsKey(s.checkpoint) && !a.expired(elapsed)) {
                s.previousElapsed = elapsed;
                s.checkpointSpawn = a.checkpointSpawn(s.checkpoint, store.checkpointSpawn(s.player, a.id));
            }
            else s.checkpoint = null; }
        try { journal(s); } catch (IOException e) { plugin.failure(p, "Could not save your inventory; join cancelled", e); return; }
        Match m = match(a);
        if (a.teams) s.team = chooseTeam(m);
        sessions.put(s.player, s); m.players.add(s.player);
        Location spawn = spectate ? (a.spectator == null ? a.start : a.spectator)
            : a.solo() || m.phase == Match.Phase.RUNNING ? spawn(s) : a.lobby;
        if (!enter(p, s, spawn)) return;
        if (!spectate) store.increment(s.player, a.id, "plays");
        plugin.message(p, "Joined " + a.name + ". /lg opens your game controls; /lg leave returns you.");
    }
    private boolean closeForEntry(Player p, Arena a, boolean spectate) {
        // InventoryCloseEvent can synchronously request a second join before the journal exists.
        UUID id = p.getUniqueId();
        Match before = matches.get(a.id);
        Arena definition = store.arenas.get(a.id);
        closingInventories.add(id);
        try { p.closeInventory(); }
        catch (RuntimeException e) { plugin.failure(p, "Could not close your inventory. Join cancelled", e); return false; }
        finally { closingInventories.remove(id); }
        if (!p.isOnline() || p.isDead()) return false;
        // Other players can take the last slot, start the game or end it inside the callback.
        Match current = matches.get(a.id);
        if (!a.enabled || store.arenas.get(a.id) != definition || before != null && before != current
            || !spectate && current != null && (players(current).size() >= a.maxPlayers
                || !a.solo() && current.phase == Match.Phase.RUNNING && !a.lateJoin)) {
            plugin.error(p, "The match changed while joining. Please try again.");
            return false;
        }
        return true;
    }
    String chooseTeam(Match m) {
        long red = m.players.stream().map(sessions::get).filter(Objects::nonNull).filter(s -> !s.spectator && s.team.equals("red")).count();
        long blue = m.players.stream().map(sessions::get).filter(Objects::nonNull).filter(s -> !s.spectator && s.team.equals("blue")).count();
        return red <= blue ? "red" : "blue";
    }
    Location spawn(Session s) {
        Location cp = s.checkpoint == null ? null : s.arena.checkpointSpawn(s.checkpoint, s.checkpointSpawn);
        if (cp != null && s.arena.inside(cp)) return cp.clone();
        if (s.arena.teams) return (s.team.equals("red") ? s.arena.redSpawn : s.arena.blueSpawn).clone();
        return s.arena.start.clone();
    }
    void prepare(Player p, Session s, boolean spectator) {
        if (s.preparing || s.restoring || session(p) != s) return;
        s.preparing = true;
        try { equip(p, s, spectator); }
        finally {
            s.preparing = false;
            // A game mode or effect callback may have requested a leave during equipment changes.
            if (s.restoring && session(p) == s) leave(p);
        }
    }
    private void equip(Player p, Session s, boolean spectator) {
        p.getInventory().clear(); p.getActivePotionEffects().forEach(e -> p.removePotionEffect(e.getType()));
        p.setGameMode(spectator ? GameMode.SPECTATOR : GameMode.ADVENTURE);
        p.setAllowFlight(spectator || s.arena.flight); p.setFlying(spectator); p.setFireTicks(0); p.setFallDistance(0);
        p.setHealth(Objects.requireNonNull(p.getAttribute(Attribute.MAX_HEALTH)).getValue()); p.setAbsorptionAmount(0);
        p.setNoDamageTicks(20); p.setFoodLevel(20); p.setSaturation(20); p.setExhaustion(0); p.setTotalExperience(0); p.setLevel(0); p.setExp(0);
        if (!spectator) {
            if (s.arena.breakBlocks || s.arena.placeBlocks) p.setGameMode(GameMode.SURVIVAL);
            String kit = s.arena.kits.containsKey(s.team) ? s.team : s.kit;
            p.getInventory().setContents(PlayerSnapshot.cloneItems(s.arena.kits.getOrDefault(kit, s.arena.loadout)));
            p.addPotionEffects(s.arena.kitEffects.getOrDefault(kit, List.of()));
            Match m = matches.get(s.arena.id);
            if (m != null && s.player.equals(m.juggernaut)) p.addPotionEffect(new org.bukkit.potion.PotionEffect(org.bukkit.potion.PotionEffectType.RESISTANCE, effectDuration(m), 1));
        }
    }
    void startPlayer(Player p, Session s) {
        if (!s.spectator && !s.restoring && session(p) == s) enter(p, s, spawn(s));
    }
    private boolean enter(Player p, Session s, Location destination) {
        try {
            boolean arrived = teleport(p, destination);
            // Other plugins can synchronously end the session during a teleport.
            if (session(p) != s || s.restoring) return false;
            if (arrived) {
                prepare(p, s, s.spectator);
                if (session(p) != s || s.restoring) return false;
                if (active(s)) p.showTitle(Title.title(Component.text(s.arena.name, NamedTextColor.AQUA), Component.text("Good luck!", NamedTextColor.GRAY)));
                return true;
            }
            plugin.error(p, "Entry teleport failed. Restoring your state.");
        } catch (RuntimeException e) { plugin.failure(p, "Could not prepare you for the game", e); }
        if (session(p) == s && !s.restoring) leave(p);
        return false;
    }
    void leave(Player p) {
        Session s = session(p); if (s == null) { recover(p); return; }
        if (!s.restoring) {
            // A fresh attempt may have ignored an expired save and left before reaching a new checkpoint.
            if (s.arena.mode == Arena.Mode.SOLO
                && (s.checkpoint != null || s.arena.expired(store.elapsed(s.player, s.arena.id)))) {
                long elapsed = s.pendingWin ? s.finishTime : s.elapsed();
                try {
                    if (s.checkpoint == null || s.arena.expired(elapsed)) store.checkpoint(s.player, s.arena.id, null, 0);
                    else store.checkpoint(s.player, s.arena.id, s.checkpoint, s.checkpointSpawn, elapsed);
                }
                catch (IOException e) { plugin.failure(p, "Could not update checkpoint time", e); }
            }
            s.restoring = true; s.carryingFlag = false;
            Match m = matches.get(s.arena.id);
            if (m != null) { m.players.remove(s.player); if (m.players.isEmpty()) cleanup(m); }
        }
        if (s.preparing) return; // Finish equipping before writing the original inventory back.
        if (p.isDead()) return; // PlayerRespawnEvent retries on the next tick.
        if (restore(p, s.snapshot, s.returnLocation)) {
            sessions.remove(s.player);
            if (s.pendingWin) completeWin(p, s);
            plugin.message(p, "You left the minigame. Your inventory and location have been restored.");
        }
    }
    boolean restore(Player p, PlayerSnapshot snapshot, Location destination) {
        // Teleport and save callbacks can request another leave before the journal is deleted.
        UUID id = p.getUniqueId();
        if (!restoresInProgress.add(id)) return false;
        try { return restoreOnce(p, snapshot, destination); }
        finally { restoresInProgress.remove(id); }
    }
    private boolean restoreOnce(Player p, PlayerSnapshot snapshot, Location destination) {
        if (p.isDead()) return false;
        try {
            if (destination == null || destination.getWorld() == null) {
                plugin.error(p, "Your return world is unavailable. Your saved inventory is safe; recovery will retry."); return false;
            }
            LoginRecovery login = loginRetries.get(p.getUniqueId());
            File file = recovery(p.getUniqueId());
            if (!teleport(p, destination)) { plugin.error(p, "Return teleport was blocked. Recovery will retry."); return false; }
            // Teleport and save callbacks can replace the journal during a successful retry.
            if (login != null && !login.matches(file)) return false;
            snapshot.restore(p); p.saveData();
            if (login != null && !login.matches(file)) return false;
            Files.deleteIfExists(file.toPath()); return true;
        } catch (Exception e) { plugin.failure(p, "Recovery is pending; your saved state has been kept", e); return false; }
    }
    private void restoreLogin(Player p) {
        LoginRecovery saved = loginRetries.get(p.getUniqueId());
        if (saved != null && restore(p, saved.snapshot(), saved.destination())) {
            loginRetries.remove(p.getUniqueId(), saved);
            plugin.message(p, "Recovered your saved state from a previous minigame.");
        }
    }
    void recover(Player p) {
        noRecoveryFile.remove(p.getUniqueId());
        if (session(p) != null) { if (session(p).restoring) leave(p); return; }
        UUID id = p.getUniqueId();
        loginRetries.remove(id);
        File f = recovery(id); if (!f.exists()) return;
        try {
            var source = Files.readAttributes(f.toPath(), BasicFileAttributes.class);
            var yaml = DataFiles.read(f);
            PlayerSnapshot snapshot = PlayerSnapshot.load(Objects.requireNonNull(yaml.getConfigurationSection("snapshot")));
            PendingWin win = disconnectedWins.get(p.getUniqueId());
            if (win != null && store.arenas.get(yaml.getString("arena")) == win.arena()) {
                Session s = new Session(p.getUniqueId(), win.arena(), snapshot);
                s.returnLocation = yaml.getLocation("return", snapshot.location());
                s.restoring = true; s.pendingWin = true; s.finishTime = win.finishTime();
                sessions.put(s.player, s);
                leave(p);
                return;
            }
            if (win != null) {
                disconnectedWins.remove(p.getUniqueId());
                plugin.getLogger().warning("Arena changed before recovery. Withheld pending win for " + p.getUniqueId() + " in " + win.arena().id);
            }
            Location destination = yaml.getLocation("return", snapshot.location());
            // A reconnect has no live Session. Retry only a validated snapshot, without rereading YAML every tick.
            loginRetries.put(id, new LoginRecovery(snapshot, destination, source));
            restoreLogin(p);
        } catch (Exception e) { plugin.failure(p, "Could not read your recovery file. Ask an administrator; it has been preserved", e); }
    }
    boolean pending(Player p) {
        UUID id = p.getUniqueId();
        if (sessions.containsKey(id)) return true;
        // Movement, damage and item events only need one negative lookup per connection.
        // Entry and explicit recovery always consult the file, even after a cached miss.
        if (noRecoveryFile.contains(id)) return false;
        if (recovery(id).exists()) return true;
        if (p.isOnline()) noRecoveryFile.add(id);
        return false;
    }
    void disconnect(Player p) {
        // Keep only the result. Reload the original inventory from the journal at login.
        Session s = session(p);
        if (s != null && s.pendingWin)
            disconnectedWins.putIfAbsent(s.player, new PendingWin(s.arena, s.finishTime, List.copyOf(s.arena.rewards)));
        leave(p);
        loginRetries.remove(p.getUniqueId());
        sessions.remove(p.getUniqueId()); // The on-disk journal survives failed restores.
        noRecoveryFile.remove(p.getUniqueId());
    }
    void cleanup(Match m) {
        // The last leave may already have cleaned up before a reward started a new match.
        if (!matches.remove(m.arena.id, m)) return;
        BlockJournal journal = journals.get(m.arena.id);
        if (journal != null) try { if (!journal.restore()) plugin.getLogger().warning("Rollback awaits a world for " + m.arena.id); }
        catch (Exception e) { plugin.getLogger().log(java.util.logging.Level.SEVERE, "Rollback failed for " + m.arena.id, e); }
    }
    List<Session> players(Match m) {
        return m.players.stream().map(sessions::get).filter(Objects::nonNull).filter(s -> !s.spectator && !s.eliminated && !s.restoring).toList();
    }
    void tick() {
        for (UUID id : List.copyOf(loginRetries.keySet())) {
            Player p = Bukkit.getPlayer(id);
            LoginRecovery saved = loginRetries.get(id);
            if (p == null || sessions.containsKey(id) || saved == null) { loginRetries.remove(id); continue; }
            try {
                if (saved.matches(recovery(id))) restoreLogin(p);
                else recover(p);
            } catch (IOException e) { recover(p); } // Recheck a removed or unreadable journal through normal recovery.
        }
        for (Match m : List.copyOf(matches.values())) {
            if (m.arena.solo()) continue;
            int count = players(m).size();
            if (m.phase != Match.Phase.RUNNING) {
                if (count < m.arena.minPlayers) { m.phase = Match.Phase.WAITING; action(m, "Waiting · " + count + "/" + m.arena.minPlayers + " players"); continue; }
                if (m.phase == Match.Phase.WAITING) { m.phase = Match.Phase.COUNTDOWN; m.remaining = m.arena.countdown; }
                if (m.remaining-- <= 0) start(m); else action(m, "Starting in " + (m.remaining + 1) + "s");
            } else {
                if (m.arena.timed() && --m.remaining <= 0) { timeout(m); continue; }
                checkWinner(m);
                if (matches.containsKey(m.arena.id)) action(m, (m.arena.timed() ? "Time · " + m.remaining + "s" : "No time limit") + "  |  " + players(m).size() + " players" + (m.arena.teams ? "  |  Red " + m.redScore + " : " + m.blueScore + " Blue" : ""));
            }
        }
        for (Session s : List.copyOf(sessions.values())) {
            Player p = Bukkit.getPlayer(s.player); if (p == null) continue;
            if (s.restoring) { leave(p); continue; }
            if (s.arena.solo() && active(s)) {
                if (s.arena.expired(s.elapsed())) { plugin.message(p, "Time is up."); leave(p); }
                else p.sendActionBar(Component.text(s.arena.name + " · " + s.elapsed() / 1000 + "s" + (s.checkpoint == null ? "" : " · Checkpoint " + s.checkpoint), NamedTextColor.AQUA));
            }
        }
    }
    static int effectDuration(Match m) { return m.arena.timed() ? Math.max(1, m.remaining) * 20 : org.bukkit.potion.PotionEffect.INFINITE_DURATION; }
    private void balanceTeams(List<Session> active) {
        int red = (int) active.stream().filter(s -> s.team.equals("red")).count();
        int difference = red - (active.size() - red);
        String larger = difference > 0 ? "red" : "blue";
        int moves = Math.abs(difference) / 2;
        // Preserve balanced choices. If players left the lobby, move the last arrivals first.
        for (Session s : active.reversed()) {
            if (moves == 0) break;
            if (!s.team.equals(larger)) continue;
            s.team = larger.equals("red") ? "blue" : "red";
            Player p = Bukkit.getPlayer(s.player);
            if (p != null) plugin.message(p, "Moved to " + s.team + " to balance the teams.");
            moves--;
        }
    }
    void start(Match m) {
        m.phase = Match.Phase.RUNNING; m.remaining = m.arena.duration;
        spawnPlayers(m);
        // A failed start teleport is not an elimination. Only an actual contest can award a win.
        if ((m.arena.mode == Arena.Mode.LIVES || m.arena.mode == Arena.Mode.SPLEEF)
            && matches.get(m.arena.id) == m && players(m).size() < 2) end(m, Set.of());
    }
    private void spawnPlayers(Match m) {
        List<Session> active = players(m);
        boolean balancedTeams = m.arena.teams && m.arena.mode != Arena.Mode.INFECTION;
        if (balancedTeams) balanceTeams(active);
        startParticipants(m, active);
        // A blocked start teleport can still remove the only opponent.
        if (balancedTeams && players(m).stream().map(s -> s.team).distinct().count() < 2) end(m, Set.of());
    }
    private void startParticipants(Match m, List<Session> active) {
        if (m.arena.mode == Arena.Mode.INFECTION) { active.forEach(s -> s.team = "blue"); if (!active.isEmpty()) active.getFirst().team = "red"; }
        for (Session s : active) { s.started = System.currentTimeMillis(); Player p = Bukkit.getPlayer(s.player); if (p != null) startPlayer(p, s); }
        // Start teleports can fail. Never grant a role or a forfeit win to a player who didn't start.
        if (m.arena.mode == Arena.Mode.JUGGERNAUT) ensureJuggernaut(m, players(m));
        if (m.arena.mode == Arena.Mode.INFECTION && (active.isEmpty() || active.getFirst().restoring || players(m).size() < 2)) end(m, Set.of());
    }
    private void ensureJuggernaut(Match m, List<Session> active) {
        if (active.size() < 2 || active.stream().anyMatch(s -> s.player.equals(m.juggernaut))) return;
        for (Session s : active) {
            Player p = Bukkit.getPlayer(s.player);
            if (p != null) { assignJuggernaut(m, p); return; }
        }
    }
    private void assignJuggernaut(Match m, Player p) {
        m.juggernaut = p.getUniqueId();
        p.addPotionEffect(new org.bukkit.potion.PotionEffect(org.bukkit.potion.PotionEffectType.RESISTANCE, effectDuration(m), 1));
        plugin.message(p, "You are the Juggernaut. Defeat other players to score.");
    }
    void action(Match m, String message) {
        for (UUID id : m.players) { Player p = Bukkit.getPlayer(id); if (p != null) p.sendActionBar(Component.text(message, NamedTextColor.AQUA)); }
    }
    void checkpoint(Player p, String id) { checkpoint(p, id, null); }
    void checkpoint(Player p, String id, Location plateSpawn) {
        Session s = session(p); if (!active(s) || !s.arena.course()) return;
        if (id == null || !id.equals(s.checkpoint) && !id.equals(s.arena.courseProgress(s.checkpoint).next())) return;
        Location spawn = s.arena.checkpointSpawn(id, plateSpawn);
        if (spawn == null || !s.arena.inside(spawn)) return;
        // Moving across one plate must not write to disk every movement tick.
        if (Objects.equals(id, s.checkpoint) && Objects.equals(spawn, s.checkpointSpawn)) return;
        try { applyCheckpoint(s.player, s.arena, s, id, spawn); }
        catch (IOException e) { plugin.failure(p, "Could not save checkpoint; try again", e); return; }
        p.playSound(p.getLocation(), "minecraft:block.amethyst_block.chime", 1, 1.3f);
        plugin.message(p, "Checkpoint saved · " + id);
    }
    void assignCheckpoint(UUID player, Arena arena, String id, Location spawn) throws IOException {
        if (!arena.course()) throw new IllegalArgumentException("Checkpoints are available only in solo courses and races.");
        if (!arena.checkpoints.containsKey(id)) throw new IllegalArgumentException("Unknown checkpoint: " + id);
        Location destination = arena.checkpointSpawn(id, spawn);
        if (destination == null || !arena.inside(destination)) throw new IllegalArgumentException("Checkpoint spawn must be inside a loaded arena world.");
        Session session = sessions.get(player);
        boolean playing = session != null && session.arena == arena;
        if (playing && !active(session)) throw new IllegalArgumentException("That player is spectating, waiting or recovering; their checkpoint cannot be changed now.");
        if (!playing && arena.mode == Arena.Mode.RACE) throw new IllegalArgumentException("The player must be actively racing in this arena.");
        applyCheckpoint(player, arena, playing ? session : null, id, destination);
    }
    private void applyCheckpoint(UUID player, Arena arena, Session session, String id, Location destination) throws IOException {
        // Only solo courses resume. Race spawns live for the duration of this session.
        if (arena.mode == Arena.Mode.SOLO) {
            long elapsed = session == null ? store.elapsed(player, arena.id) : session.elapsed();
            store.checkpoint(player, arena.id, id, destination, elapsed);
        }
        if (session != null) { session.checkpoint = id; session.checkpointSpawn = destination; }
    }
    void revert(Player p) {
        Session s = session(p); if (!active(s)) { plugin.error(p, "You are not playing an active game."); return; }
        if (teleport(p, spawn(s))) { p.setFallDistance(0); p.setFireTicks(0); }
    }
    void finish(Player p) {
        Session s = session(p); if (!active(s)) return;
        if (!s.arena.course()) { plugin.error(p, "This game is won through its objective."); return; }
        String next = s.arena.courseProgress(s.checkpoint).next();
        if (next != null) { plugin.error(p, "Visit checkpoint " + next + " before finishing."); return; }
        if (s.arena.solo()) win(s); else end(match(s.arena), Set.of(s.player));
    }
    void win(Session s) {
        Player p = Bukkit.getPlayer(s.player); if (p == null) return;
        long elapsed = s.elapsed();
        if (s.arena.solo() && s.arena.expired(elapsed)) plugin.message(p, "Time is up.");
        else { s.pendingWin = true; s.finishTime = elapsed; }
        leave(p);
    }
    void completeWin(Player p, Session s) {
        PendingWin pending = disconnectedWins.remove(s.player);
        try { store.win(s.player, s.arena.id, s.finishTime); }
        catch (IOException e) { plugin.failure(p, "Could not save your result; rewards were withheld", e); return; }
        if (pending != null && !pending.rewards().equals(s.arena.rewards)) {
            plugin.message(p, "Your win was saved. The arena's rewards changed during recovery.");
            plugin.getLogger().warning("Withheld changed reward commands for " + s.player + " in " + s.arena.id);
            return;
        }
        plugin.message(p, "You won " + s.arena.name + " in " + s.finishTime / 1000.0 + "s!");
        List<String> rewards = List.copyOf(s.arena.rewards);
        for (int i = 0; i < rewards.size(); i++) {
            String command = rewards.get(i).replace("{player}", p.getName()).replace("{uuid}", s.player.toString()).replace("{arena}", s.arena.id);
            String context = "Reward " + (i + 1) + " for " + s.player + " in " + s.arena.id;
            try {
                if (!Bukkit.dispatchCommand(Bukkit.getConsoleSender(), command)) plugin.getLogger().warning(context + " was not recognized.");
            } catch (RuntimeException e) {
                // A third-party command must not interrupt restoration of the remaining players.
                plugin.getLogger().log(java.util.logging.Level.SEVERE, context + " failed.", e);
            }
        }
    }
    void end(Match m, Set<UUID> winners) {
        if (matches.get(m.arena.id) != m || m.phase == Match.Phase.ENDING) return;
        m.phase = Match.Phase.ENDING;
        try {
            List<Session> all = m.players.stream().map(sessions::get).filter(Objects::nonNull).toList();
            for (Session s : all) {
                // A synchronous reward or teleport callback may have already moved this player.
                Player p = Bukkit.getPlayer(s.player); if (p == null || session(p) != s) continue;
                if (winners.contains(s.player)) win(s); else { plugin.message(p, "Match ended."); leave(p); }
            }
            cleanup(m);
        } finally { m.phase = Match.Phase.WAITING; }
    }
    void timeout(Match m) {
        List<Session> active = players(m);
        if (m.arena.mode == Arena.Mode.INFECTION) { end(m, teamWinners(m, "blue")); return; }
        if (m.arena.mode == Arena.Mode.RACE) { end(m, Set.of()); return; }
        if (m.arena.teams) { end(m, m.redScore == m.blueScore ? Set.of() : teamWinners(m, m.redScore > m.blueScore ? "red" : "blue")); return; }
        int best = active.stream().mapToInt(s -> s.score).max().orElse(0);
        List<Session> leaders = active.stream().filter(s -> s.score == best).toList();
        end(m, best > 0 && leaders.size() == 1 ? Set.of(leaders.getFirst().player) : Set.of());
    }
    Set<UUID> teamWinners(Match m, String team) {
        Set<UUID> result = new HashSet<>(); for (Session s : players(m)) if (s.team.equals(team)) result.add(s.player); return result;
    }
    void checkWinner(Match m) {
        if (m.phase != Match.Phase.RUNNING) return;
        List<Session> active = players(m);
        if (active.isEmpty()) { end(m, Set.of()); return; }
        if (m.arena.mode == Arena.Mode.INFECTION) {
            if (active.stream().noneMatch(s -> s.team.equals("blue"))) end(m, teamWinners(m, "red"));
            else if (active.stream().noneMatch(s -> s.team.equals("red"))) end(m, teamWinners(m, "blue"));
            return;
        }
        if (m.arena.mode == Arena.Mode.LIVES || m.arena.mode == Arena.Mode.SPLEEF) {
            Set<String> teams = new HashSet<>(); active.forEach(s -> teams.add(s.team));
            if (m.arena.teams && teams.size() == 1) end(m, teamWinners(m, active.getFirst().team));
            else if (!m.arena.teams && active.size() == 1) end(m, Set.of(active.getFirst().player));
        } else if (active.size() < 2 && m.arena.minPlayers >= 2) end(m, Set.of());
        else if (m.arena.mode == Arena.Mode.JUGGERNAUT) ensureJuggernaut(m, active);
    }
    void score(Session s, int amount) {
        if (!active(s)) return;
        s.score += amount; Match m = match(s.arena);
        if (s.arena.teams) { if (s.team.equals("red")) m.redScore += amount; else m.blueScore += amount; }
        if (s.arena.solo() && s.score >= s.arena.target) { win(s); return; }
        if (s.arena.teams && (m.redScore >= s.arena.target || m.blueScore >= s.arena.target)) end(m, teamWinners(m, s.team));
        else if (!s.arena.teams && s.score >= s.arena.target) end(m, Set.of(s.player));
    }
    void died(Player p, Player killer) {
        Session victim = session(p); if (!active(victim)) return;
        victim.carryingFlag = false; store.increment(victim.player, victim.arena.id, "deaths");
        Session attacker = killer == null ? null : session(killer);
        if (active(attacker) && attacker != victim && attacker.arena == victim.arena && (!victim.arena.teams || !attacker.team.equals(victim.team))) {
            store.increment(attacker.player, attacker.arena.id, "kills");
            switch (victim.arena.mode) {
                case KILLS -> score(attacker, 1);
                case JUGGERNAUT -> {
                    Match m = match(victim.arena);
                    if (attacker.player.equals(m.juggernaut)) score(attacker, 1);
                    else if (victim.player.equals(m.juggernaut)) assignJuggernaut(m, killer);
                }
                default -> {}
            }
        }
        if (victim.restoring) return;
        if (victim.arena.mode == Arena.Mode.INFECTION) victim.team = "red";
        if (victim.arena.mode == Arena.Mode.LIVES || victim.arena.mode == Arena.Mode.SPLEEF) {
            if (--victim.lives <= 0) { victim.eliminated = true; victim.spectator = true; }
        }
        checkWinner(match(victim.arena));
    }
    void recoverBlocks() throws IOException {
        File dir = store.file("rollback"); File[] files = dir.listFiles((d, name) -> name.endsWith(".log"));
        if (files == null) return;
        for (File f : files) {
            String id = f.getName().replaceFirst("\\.log$", "");
            BlockJournal j = new BlockJournal(f); j.load(); journals.put(id, j);
            if (!j.restore()) plugin.getLogger().warning("Load the missing world and run /lg admin recover: " + id);
        }
    }
    boolean record(org.bukkit.block.Block block, Arena a) {
        try { return journals.computeIfAbsent(a.id, id -> new BlockJournal(store.file("rollback/" + id + ".log"))).record(block, plugin.getConfig().getInt("max-recorded-blocks", 50000)); }
        catch (IOException e) { plugin.getLogger().log(java.util.logging.Level.SEVERE, "Cannot record arena block; change cancelled", e); return false; }
    }
}
