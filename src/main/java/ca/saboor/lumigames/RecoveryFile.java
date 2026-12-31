package ca.saboor.lumigames;

import org.bukkit.Location;

/** Only a fully decoded RecoveryJournal can be applied to a player. */
sealed interface RecoveryFile permits RecoveryJournal, RecoveryFile.WaitingForWorld {
    String source();
    Location destination();
    record WaitingForWorld(String source, String world) implements RecoveryFile {
        @Override public Location destination() { return null; }
    }
}
