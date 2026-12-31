package ca.saboor.lumigames;

import java.io.*;
import java.nio.file.Files;
import java.util.*;
import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.title.Title;

final class GameEngine {
    // Matches may use a loaded copy. Track the registered definition separately to detect replacement.
    private record PendingWin(Arena arena, Arena definition, String sessionId, long finishTime, List<String> rewards) {}
    private final Map<UUID, PendingWin> pendingWins = new HashMap<>();
    final Lumigames plugin;
    final Store store;
    private final Set<UUID> closingInventories = new HashSet<>();
    private final Set<UUID> disconnecting = new HashSet<>();
    final Map<UUID, Session> sessions = new HashMap<>();
    private final Set<UUID> noRecoveryFile = new HashSet<>();
    final Map<String, Match> matches = new HashMap<>();
    final Map<String, BlockJournal> journals = new HashMap<>();
    private final Set<UUID> restoresInProgress = new HashSet<>();
    final Set<UUID> internalTeleport = new HashSet<>();
    private final Map<UUID, RecoveryFile> loginRetries = new HashMap<>();
    private boolean stopping;
    GameEngine(Lumigames plugin, Store store) { this.plugin = plugin; this.store = store; }
    File recovery(UUID id) { return store.file("recovery/" + id + ".yml"); }
    Session session(Player p) { return sessions.get(p.getUniqueId()); }
    Match match(Arena a) { return matches.computeIfAbsent(a.id, ignored -> new Match(a)); }
    private boolean ready(Session s) {
        return !stopping && s != null && s.joined && sessions.get(s.player) == s && !s.restoring && !s.preparing && !internalTeleport.contains(s.player);
    }
    boolean inLobby(Session s) {
        if (!ready(s) || s.spectator || s.arena.solo()) return false;
        Match m = matches.get(s.arena.id);
        return m != null && m.inLobby();
    }
    boolean running(Session s) {
        if (!ready(s)) return false;
        Match m = matches.get(s.arena.id);
        return m != null && (s.arena.solo() ? !m.transitioning() : m.phase == Match.Phase.RUNNING);
    }
    boolean active(Session s) { return running(s) && !s.spectator && !s.eliminated; }
    private boolean teleport(Player p, Location destination) {
        UUID id = p.getUniqueId();
        if (destination == null || !destination.isWorldLoaded() || !internalTeleport.add(id)) return false;
        Session game = session(p);
        boolean inGame = game != null && !game.restoring;
        try { return p.teleport(destination, TeleportCause.PLUGIN); }
        finally {
            internalTeleport.remove(id);
            // PlayerTeleportEvent runs before the server applies the destination. A nested
            // return would be overwritten by the outer teleport after deleting the backup.
            if (inGame && game.restoring) leave(p, game);
        }
    }
    void journal(Session s) throws IOException {
        noRecoveryFile.remove(s.player);
        s.recovery = RecoveryJournal.write(recovery(s.player), s);
        pendingWins.remove(s.player);
    }
    private boolean eligibleToJoin(Player p, Arena a, boolean spectate) {
        if (stopping || !p.isOnline()) return false;
        if (!p.hasPermission("lumigames.play")) { plugin.error(p, "You cannot join minigames."); return false; }
        if (a.requirePermission && !p.hasPermission("lumigames.arena." + a.id)) { plugin.error(p, "You cannot enter this arena."); return false; }
        if (spectate && !p.hasPermission("lumigames.spectate")) { plugin.error(p, "You cannot spectate."); return false; }
        if (p.isDead() || p.isInsideVehicle() || !p.getPassengers().isEmpty()) {
            plugin.error(p, "Respawn and leave your vehicle before joining."); return false;
        }
        return true;
    }
    void join(Player p, Arena a, boolean spectate) {
        if (closingInventories.contains(p.getUniqueId()) || disconnecting.contains(p.getUniqueId())) return;
        if (!eligibleToJoin(p, a, spectate)) return;
        noRecoveryFile.remove(p.getUniqueId());
        if (pending(p)) { plugin.error(p, "Leave your current game or finish recovery first."); return; }
        if (!a.enabled || !a.problems().isEmpty()) { plugin.error(p, "This arena is unavailable or needs setup."); return; }
        Match current = matches.get(a.id);
        if (current != null && current.transitioning()) { plugin.error(p, "This match is starting or ending. Please try again."); return; }
        if (journals.containsKey(a.id) && journals.get(a.id).pending() && !matches.containsKey(a.id)) { plugin.error(p, "Arena rollback is pending. Ask an administrator to load its world and recover it."); return; }
        if (!spectate && current != null && (players(current).size() >= a.maxPlayers || !a.solo() && current.phase == Match.Phase.RUNNING && !a.lateJoin)) { plugin.error(p, "This match is full or already running."); return; }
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
        if (!enter(p, s, spawn(s))) return;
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
        // A close listener may have changed permissions or mounted the player.
        if (!eligibleToJoin(p, a, spectate)) return false;
        // Other players can take the last slot, start the game or end it inside the callback.
        Match current = matches.get(a.id);
        if (!a.enabled || store.arenas.get(a.id) != definition || before != null && before != current
            || current != null && current.transitioning()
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
        if (s.spectator) return (s.arena.spectator == null ? s.arena.start : s.arena.spectator).clone();
        Match m = matches.get(s.arena.id);
        if (!s.arena.solo() && m != null && m.inLobby()) return s.arena.lobby.clone();
        Location cp = s.checkpoint == null ? null : s.arena.checkpointSpawn(s.checkpoint, s.checkpointSpawn);
        if (cp != null && s.arena.inside(cp)) return cp.clone();
        if (s.arena.teams) return (s.team.equals("red") ? s.arena.redSpawn : s.arena.blueSpawn).clone();
        return s.arena.start.clone();
    }
    boolean prepare(Player p, Session s) {
        if (s.preparing || s.restoring || session(p) != s) return false;
        s.preparing = true;
        boolean equipped = false;
        try {
            equipped = equip(p, s);
            if (!equipped && !s.restoring) plugin.error(p, "The required game mode was blocked. Restoring your state.");
        } catch (RuntimeException e) {
            plugin.failure(p, "Could not prepare you for the game", e);
        } finally {
            s.preparing = false;
            // A game mode or effect callback may have requested a leave during equipment changes.
            if (!equipped || s.restoring) leave(p, s);
        }
        return equipped && !s.restoring && session(p) == s;
    }
    private boolean equip(Player p, Session s) {
        GameMode mode = s.spectator ? GameMode.SPECTATOR
            : s.arena.breakBlocks || s.arena.placeBlocks ? GameMode.SURVIVAL : GameMode.ADVENTURE;
        p.getInventory().clear(); p.getActivePotionEffects().forEach(e -> p.removePotionEffect(e.getType()));
        if (s.restoring) return false;
        p.setGameMode(mode);
        if (s.restoring || p.getGameMode() != mode) return false;
        p.setAllowFlight(s.spectator || s.arena.flight); p.setFlying(s.spectator); p.setFireTicks(0); p.setFallDistance(0);
        p.setHealth(Objects.requireNonNull(p.getAttribute(Attribute.MAX_HEALTH)).getValue()); p.setAbsorptionAmount(0);
        p.setNoDamageTicks(20); p.setFoodLevel(20); p.setSaturation(20); p.setExhaustion(0); p.setTotalExperience(0); p.setLevel(0); p.setExp(0);
        if (!s.spectator) {
            String kit = s.arena.kits.containsKey(s.team) ? s.team : s.kit;
            p.getInventory().setContents(PlayerSnapshot.cloneItems(s.arena.kits.getOrDefault(kit, s.arena.loadout)));
            p.addPotionEffects(s.arena.kitEffects.getOrDefault(kit, List.of()));
            Match m = matches.get(s.arena.id);
            if (m != null && s.player.equals(m.juggernaut)) p.addPotionEffect(new org.bukkit.potion.PotionEffect(org.bukkit.potion.PotionEffectType.RESISTANCE, effectDuration(m), 1));
        }
        return p.getGameMode() == mode;
    }
    boolean startPlayer(Player p, Session s) {
        return !s.spectator && !s.restoring && session(p) == s && enter(p, s, spawn(s));
    }
    private boolean enter(Player p, Session s, Location destination) {
        try {
            boolean arrived = teleport(p, destination);
            // Other plugins can synchronously end the session during a teleport.
            if (session(p) != s || s.restoring) return false;
            if (arrived) {
                if (!prepare(p, s)) return false;
                // A reserved slot counts towards capacity, but cannot earn a team win until entry succeeds.
                if (!s.joined) {
                    s.joined = true;
                    if (!s.spectator) store.increment(s.player, s.arena.id, "plays");
                }
                if (active(s)) showStart(p, s.arena);
                return session(p) == s && !s.restoring;
            }
            plugin.error(p, "Entry teleport failed. Restoring your state.");
        } catch (RuntimeException e) { plugin.failure(p, "Could not prepare you for the game", e); }
        if (!s.restoring) leave(p, s);
        return false;
    }
    private void showStart(Player p, Arena arena) {
        p.showTitle(Title.title(Component.text(arena.name, NamedTextColor.AQUA), Component.text("Good luck!", NamedTextColor.GRAY)));
    }
    void leave(Player p) {
        Session s = session(p);
        if (s == null) recover(p);
        else leave(p, s);
    }
    void leave(Player p, Session s) {
        // Scheduled work and message callbacks can outlive the session they refer to.
        if (session(p) != s) return;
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
            if (m != null) {
                m.players.remove(s.player);
                // A late rejoin before the next role assignment is a different session.
                if (s.player.equals(m.juggernaut)) m.juggernaut = null;
                if (m.players.isEmpty()) cleanup(m);
                // A replacement can arrive before the next one-second tick.
                else if (m.phase == Match.Phase.COUNTDOWN && players(m).size() < m.arena.minPlayers)
                    m.phase = Match.Phase.WAITING;
            }
        }
        if (s.preparing || internalTeleport.contains(s.player)) return; // Finish the current operation before restoring.
        restore(p, s);
    }
    private void restore(Player p, Session game) {
        UUID id = p.getUniqueId();
        if (!restoresInProgress.add(id)) return;
        File file = recovery(id);
        RecoveryJournal saved = null;
        boolean restored = false;
        try {
            RecoveryFile cached = game == null ? loginRetries.get(id) : game.recovery;
            if (Files.notExists(file.toPath())) {
                if (cached == null) {
                    loginRetries.remove(id);
                    pendingWins.remove(id);
                    return;
                }
                // A retry can hold the only copy. Recreate the exact source before validating it.
                DataFiles.createContent(cached.source(), file);
            }
            RecoveryFile loaded;
            try {
                loaded = RecoveryJournal.read(file, cached, id, p.getInventory().getSize());
            } catch (IOException | RuntimeException e) {
                loginRetries.remove(id);
                if (game == null || !game.recoveryReadFailed)
                    plugin.failure(p, "Could not read your recovery file. Ask an administrator. The file has been preserved", e);
                if (game != null) game.recoveryReadFailed = true;
                return;
            }
            if (game == null) loginRetries.put(id, loaded);
            else {
                game.recoveryReadFailed = false;
                game.recovery = loaded;
            }
            if (loaded instanceof RecoveryFile.WaitingForWorld waiting) {
                if (waiting != cached) plugin.error(p, "Waiting for world " + waiting.world() + " to load. Recovery will retry.");
                return;
            }
            saved = (RecoveryJournal) loaded;
            if (p.isDead()) return; // PlayerRespawnEvent retries on the next tick.
            Location destination = saved.destination();
            if (destination == null) {
                plugin.error(p, "Your return world is unavailable. Your saved inventory is safe; recovery will retry."); return;
            }
            if (!teleport(p, destination)) {
                plugin.error(p, "Return teleport was blocked. Recovery will retry."); return;
            }
            // Teleports, inventory changes and saves can all run third-party callbacks.
            if (!currentRecovery(p, game, saved, file)) return;
            if (!saved.snapshot().restore(p)) {
                plugin.error(p, "Your original game mode could not be restored. Recovery will retry."); return;
            }
            if (!currentRecovery(p, game, saved, file)) return;
            p.saveData();
            if (!currentRecovery(p, game, saved, file)) return;
            Files.delete(file.toPath());
            restored = true;
        } catch (Exception e) {
            plugin.failure(p, "Recovery is pending; your saved state has been kept", e);
            return;
        } finally {
            restoresInProgress.remove(id);
            // A callback can remove the file even on a failed teleport. On quit there
            // may be no further tick with the cached copy. Never replace an edited file.
            if (!restored && saved != null && Files.notExists(file.toPath())) {
                try { DataFiles.createContent(saved.source(), file); }
                catch (IOException e) { plugin.failure(p, "Could not recreate the missing recovery file for " + id, e); }
            }
        }
        if (game != null) sessions.remove(id, game);
        loginRetries.remove(id);
        completeWin(p, saved);
        plugin.message(p, game == null ? "Recovered your saved state from a previous minigame."
            : "You left the minigame. Your inventory and location have been restored.");
    }
    private boolean currentRecovery(Player p, Session game, RecoveryJournal saved, File file) throws IOException {
        // A disconnect inside a callback drops the session or login retry. The next
        // connection must restore from disk even if the old Player still accepts writes.
        boolean current = game == null ? loginRetries.get(p.getUniqueId()) == saved : session(p) == game;
        return current && !p.isDead() && saved.matches(file);
    }
    void recover(Player p) {
        noRecoveryFile.remove(p.getUniqueId());
        Session game = session(p);
        if (game == null) restore(p, null);
        else if (game.restoring) leave(p, game);
    }
    void recoverOnline() {
        // One player's return can change the live online collection or replace a connection.
        for (Player p : List.copyOf(Bukkit.getOnlinePlayers())) {
            if (stopping) return;
            if (Bukkit.getPlayer(p.getUniqueId()) == p) recover(p);
        }
    }
    boolean pending(Player p) {
        UUID id = p.getUniqueId();
        if (sessions.containsKey(id) || loginRetries.containsKey(id) || restoresInProgress.contains(id)) return true;
        // Movement, damage and item events only need one negative lookup per connection.
        // Entry and explicit recovery always consult the file, even after a cached miss.
        if (noRecoveryFile.contains(id)) return false;
        if (recovery(id).exists()) return true;
        if (p.isOnline()) noRecoveryFile.add(id);
        return false;
    }
    void shutdown() {
        if (stopping) return;
        stopping = true;
        // Players can remain online through a plugin disable. A login retry may hold
        // the only backup, and an in-flight teleport or kit change must finish its leave.
        for (Player p : List.copyOf(Bukkit.getOnlinePlayers())) {
            if (session(p) != null || loginRetries.containsKey(p.getUniqueId())) leave(p);
        }
    }
    void disconnect(Player p) {
        UUID id = p.getUniqueId();
        if (!disconnecting.add(id)) return;
        Session s = session(p);
        try { leave(p); }
        finally {
            loginRetries.remove(id);
            if (s != null) sessions.remove(id, s); // The journal survives failed restores.
            noRecoveryFile.remove(id);
            disconnecting.remove(id);
        }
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
    private List<Session> roster(Match m) {
        return m.players.stream().map(sessions::get).filter(Objects::nonNull).toList();
    }
    void tick() {
        for (var retry : Map.copyOf(loginRetries).entrySet()) {
            UUID id = retry.getKey();
            if (loginRetries.get(id) != retry.getValue()) continue;
            Player p = Bukkit.getPlayer(id);
            if (p == null || sessions.containsKey(id)) loginRetries.remove(id);
            else restore(p, null);
        }
        for (Match m : List.copyOf(matches.values())) {
            if (m.arena.solo() || m.transitioning() || matches.get(m.arena.id) != m) continue;
            if (m.inLobby()) {
                int count = players(m).size();
                if (count < m.arena.minPlayers) { m.phase = Match.Phase.WAITING; action(m, "Waiting · " + count + "/" + m.arena.minPlayers + " players"); continue; }
                if (m.phase == Match.Phase.WAITING) { m.phase = Match.Phase.COUNTDOWN; m.remaining = m.arena.countdown; }
                if (m.remaining-- <= 0) start(m); else action(m, "Starting in " + (m.remaining + 1) + "s");
            } else {
                if (m.arena.timed() && --m.remaining <= 0) { timeout(m); continue; }
                checkWinner(m);
                if (matches.get(m.arena.id) == m) action(m, (m.arena.timed() ? "Time · " + m.remaining + "s" : "No time limit") + "  |  " + players(m).size() + " players" + (m.arena.teams ? "  |  Red " + m.redScore + " : " + m.blueScore + " Blue" : ""));
            }
        }
        for (Session s : List.copyOf(sessions.values())) {
            Player p = Bukkit.getPlayer(s.player); if (p == null) continue;
            if (s.restoring) { leave(p, s); continue; }
            if (s.arena.solo() && active(s)) {
                if (s.arena.expired(s.elapsed())) { plugin.message(p, "Time is up."); leave(p, s); }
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
    boolean start(Match m) {
        if (matches.get(m.arena.id) != m || m.arena.solo() || !m.inLobby()) return false;
        List<Session> entrants = players(m);
        if (entrants.size() < m.arena.minPlayers || !entrants.stream().allMatch(this::ready)) return false;
        // Teleport and equipment listeners can synchronously stop the round or remove opponents.
        m.phase = Match.Phase.STARTING;
        try {
            if (m.arena.mode == Arena.Mode.INFECTION) {
                entrants.forEach(s -> s.team = "blue");
                entrants.getFirst().team = "red";
            } else if (m.arena.teams) balanceTeams(entrants);
            for (Session s : entrants) {
                if (matches.get(m.arena.id) != m) return true;
                Player p = Bukkit.getPlayer(s.player);
                if (p != null) startPlayer(p, s);
                else { m.players.remove(s.player); sessions.remove(s.player, s); } // Recover from the journal on login.
            }
            if (matches.get(m.arena.id) != m) return true;
            List<Session> participants = players(m);
            if (participants.size() < m.arena.minPlayers
                || m.arena.teams && participants.stream().map(s -> s.team).distinct().count() < 2) {
                end(m, Set.of());
                return true;
            }
            long started = System.currentTimeMillis();
            participants.forEach(s -> s.started = started);
            m.remaining = m.arena.duration;
            m.phase = Match.Phase.RUNNING;
            if (m.arena.mode == Arena.Mode.JUGGERNAUT) ensureJuggernaut(m, participants);
            for (Session s : participants) {
                Player p = Bukkit.getPlayer(s.player);
                if (p != null && active(s)) showStart(p, m.arena);
            }
            return true;
        } finally {
            if (m.phase == Match.Phase.STARTING) end(m, Set.of());
        }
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
        Match.Phase phase = m.phase;
        Component status = Component.text(message, NamedTextColor.AQUA);
        for (Session s : roster(m)) {
            if (m.phase != phase || matches.get(m.arena.id) != m) break;
            if (sessions.get(s.player) != s || s.restoring) continue;
            Player p = Bukkit.getPlayer(s.player);
            if (p != null) p.sendActionBar(status);
        }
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
        teleportToSpawn(p, s);
    }
    boolean teleportToSpawn(Player p, Session s) {
        if (session(p) != s || !active(s) || !teleport(p, spawn(s))) return false;
        if (session(p) == s && !s.restoring) { p.setFallDistance(0); p.setFireTicks(0); }
        return true;
    }
    void finish(Player p) {
        Session s = session(p); if (!active(s)) return;
        if (!s.arena.course()) { plugin.error(p, "This game is won through its objective."); return; }
        String next = s.arena.courseProgress(s.checkpoint).next();
        if (next != null) { plugin.error(p, "Visit checkpoint " + next + " before finishing."); return; }
        if (s.arena.solo()) win(s); else end(match(s.arena), Set.of(s.player));
    }
    void win(Session s) {
        Player p = Bukkit.getPlayer(s.player); if (p == null || !active(s)) return;
        long elapsed = s.elapsed();
        if (s.arena.solo() && s.arena.expired(elapsed)) plugin.message(p, "Time is up.");
        else queueWin(s, elapsed);
        leave(p, s);
    }
    private void queueWin(Session s, long elapsed) {
        s.pendingWin = true; s.finishTime = elapsed;
        pendingWins.put(s.player, new PendingWin(s.arena, store.arenas.get(s.arena.id), s.sessionId,
            elapsed, List.copyOf(s.arena.rewards)));
    }
    private void completeWin(Player p, RecoveryJournal saved) {
        UUID id = p.getUniqueId();
        PendingWin win = pendingWins.remove(id);
        if (win == null) return;
        Arena arena = win.arena();
        if (!win.sessionId().equals(saved.session()) || !arena.id.equals(saved.arena())
            || store.arenas.get(arena.id) != win.definition()) {
            plugin.getLogger().warning("Arena or session changed before recovery. Withheld pending win for " + id + " in " + arena.id);
            return;
        }
        try { store.win(id, arena.id, win.finishTime()); }
        catch (IOException e) { plugin.failure(p, "Could not save your result; rewards were withheld", e); return; }
        if (!win.rewards().equals(arena.rewards)) {
            plugin.message(p, "Your win was saved. The arena's rewards changed during recovery.");
            plugin.getLogger().warning("Withheld changed reward commands for " + id + " in " + arena.id);
            return;
        }
        plugin.message(p, "You won " + arena.name + " in " + win.finishTime() / 1000.0 + "s!");
        for (int i = 0; i < win.rewards().size(); i++) {
            String command = win.rewards().get(i).replace("{player}", p.getName()).replace("{uuid}", id.toString()).replace("{arena}", arena.id);
            String context = "Reward " + (i + 1) + " for " + id + " in " + arena.id;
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
            List<Session> all = roster(m);
            // Decide every result before the first return or reward can disconnect a teammate.
            long finished = System.currentTimeMillis();
            for (Session s : all) {
                if (s.joined && !s.spectator && !s.eliminated && !s.restoring && winners.contains(s.player))
                    queueWin(s, s.elapsedAt(finished));
            }
            for (Session s : all) {
                // A synchronous reward or teleport callback may have already moved this player.
                if (sessions.get(s.player) != s || s.restoring) continue;
                Player p = Bukkit.getPlayer(s.player);
                if (p == null) { sessions.remove(s.player, s); continue; } // Recover on login.
                if (!s.pendingWin) plugin.message(p, "Match ended.");
                leave(p, s);
            }
            cleanup(m);
        } finally { m.phase = Match.Phase.WAITING; }
    }
    void timeout(Match m) {
        // A departure since the last tick may already have decided the round.
        if (m.arena.elimination() || m.arena.mode == Arena.Mode.INFECTION) {
            checkWinner(m);
            if (matches.get(m.arena.id) != m) return;
        }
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
        if (m.arena.elimination()) {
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
        // Scoring the kill may already have retired the match and detached this session.
        if (!active(victim)) return;
        if (victim.arena.mode == Arena.Mode.INFECTION) victim.team = "red";
        if (victim.arena.elimination()) {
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
