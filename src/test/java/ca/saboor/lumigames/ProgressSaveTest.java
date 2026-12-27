package ca.saboor.lumigames;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProgressSaveTest {
    @TempDir Path dir;
    final UUID id = UUID.randomUUID();
    final List<Runnable> queue = new ArrayList<>();
    Lumigames plugin;
    Store store;

    @BeforeEach void setup() throws IOException {
        plugin = mock(Lumigames.class);
        when(plugin.getDataFolder()).thenReturn(dir.toFile());
        doAnswer(call -> { queue.add(call.getArgument(0)); return null; }).when(plugin).saveProgressAsync(any());
        store = reload();
    }
    Store reload() throws IOException {
        Store loaded = new Store(plugin);
        loaded.load();
        return loaded;
    }
    @Test void delayedAutosavesCannotUndoCheckpointOrWin() throws IOException {
        store.saveAsync();
        store.checkpoint(id, "course", "one", 123);
        queue.getFirst().run();
        assertEquals("one", reload().checkpoint(id, "course"));

        store.saveAsync();
        store.win(id, "course", 456);
        queue.getLast().run();
        Store loaded = reload();
        assertNull(loaded.checkpoint(id, "course"));
        assertEquals(1, loaded.stat(id, "course", "wins"));
    }
    @Test void autosaveCapturesOnlyTheStateAtSubmission() throws IOException {
        store.increment(id, "course", "plays");
        store.saveAsync();
        store.increment(id, "course", "plays");
        queue.getFirst().run();
        assertEquals(1, reload().stat(id, "course", "plays"));
        store.saveAsync();
        queue.getLast().run();
        assertEquals(2, reload().stat(id, "course", "plays"));
    }
    @Test void failedImmediateSaveDoesNotInvalidatePendingAutosave() throws IOException {
        store.increment(id, "course", "plays");
        store.saveAsync();
        Path target = Files.createDirectory(dir.resolve("progress.yml"));
        assertThrows(IOException.class, () -> store.checkpoint(id, "course", "one", 123));
        Files.delete(target);
        queue.getFirst().run();
        assertEquals(1, reload().stat(id, "course", "plays"));
    }
}
