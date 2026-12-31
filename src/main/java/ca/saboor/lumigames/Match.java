package ca.saboor.lumigames;

import java.util.*;

final class Match {
    enum Phase { WAITING, COUNTDOWN, STARTING, RUNNING, ENDING }
    final Arena arena;
    final LinkedHashSet<UUID> players = new LinkedHashSet<>();
    Phase phase = Phase.WAITING;
    int remaining, redScore, blueScore;
    UUID juggernaut;
    Match(Arena arena) { this.arena = arena; }
    boolean inLobby() { return phase == Phase.WAITING || phase == Phase.COUNTDOWN; }
    boolean transitioning() { return phase == Phase.STARTING || phase == Phase.ENDING; }
}
