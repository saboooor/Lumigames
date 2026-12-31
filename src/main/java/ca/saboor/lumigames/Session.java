package ca.saboor.lumigames;

import java.util.*;
import org.bukkit.Location;

final class Session {
    final UUID player;
    final String sessionId = UUID.randomUUID().toString();
    final Arena arena;
    final PlayerSnapshot snapshot;
    RecoveryJournal recovery;
    long started = System.currentTimeMillis();
    long previousElapsed;
    int lives, score;
    String team = "", checkpoint, kit = "default";
    boolean spectator, eliminated, restoring, carryingFlag, pendingWin;
    boolean preparing, recoveryReadFailed;
    long finishTime;
    Location returnLocation, checkpointSpawn;
    final Set<Integer> treasures = new HashSet<>();
    final Set<Location> scoredSigns = new HashSet<>();
    Session(UUID player, Arena arena, PlayerSnapshot snapshot) {
        this.player = player; this.arena = arena; this.snapshot = snapshot; lives = arena.lives;
        returnLocation = arena.exit == null ? snapshot.location().clone() : arena.exit.clone();
    }
    long elapsed() { return previousElapsed + System.currentTimeMillis() - started; }
}
