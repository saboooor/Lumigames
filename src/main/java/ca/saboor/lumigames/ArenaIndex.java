package ca.saboor.lumigames;

import java.util.*;
import org.bukkit.Location;

/** Narrow movement and block events to nearby arenas before checking exact cuboid bounds. */
final class ArenaIndex {
    private static final int CELL_SHIFT = 7; // 128 blocks, including negative coordinates.
    private static final int MAX_CELLS_PER_ARENA = 256;
    private record Cell(UUID world, int x, int z) {}
    private final Map<Cell, List<String>> cells = new HashMap<>();
    private final Set<UUID> scanWorlds = new HashSet<>();
    private final Map<String, Arena> arenas;

    ArenaIndex(Map<String, Arena> arenas) {
        this.arenas = arenas;
        for (Arena a : arenas.values()) {
            if (!a.enabled || a.corner1 == null || a.corner2 == null || a.corner1.getWorld() == null) continue;
            UUID world = a.corner1.getWorld().getUID();
            if (scanWorlds.contains(world)) continue;
            int x1 = a.corner1.getBlockX() >> CELL_SHIFT, x2 = a.corner2.getBlockX() >> CELL_SHIFT;
            int z1 = a.corner1.getBlockZ() >> CELL_SHIFT, z2 = a.corner2.getBlockZ() >> CELL_SHIFT;
            if ((Math.abs(x1 - x2) + 1L) * (Math.abs(z1 - z2) + 1L) > MAX_CELLS_PER_ARENA) {
                // Keep huge imported cuboids bounded and preserve first-match order for their world.
                scanWorlds.add(world);
                continue;
            }
            for (int x = Math.min(x1, x2); x <= Math.max(x1, x2); x++)
                for (int z = Math.min(z1, z2); z <= Math.max(z1, z2); z++)
                    cells.computeIfAbsent(new Cell(world, x, z), ignored -> new ArrayList<>()).add(a.id);
        }
    }
    Arena find(Location location) {
        if (location == null || location.getWorld() == null) return null;
        UUID world = location.getWorld().getUID();
        Collection<String> candidates = scanWorlds.contains(world) ? arenas.keySet()
            : cells.getOrDefault(new Cell(world, location.getBlockX() >> CELL_SHIFT, location.getBlockZ() >> CELL_SHIFT), List.of());
        for (String id : candidates) {
            // An editor rollback may have replaced the definition at this ID.
            Arena a = arenas.get(id);
            if (a != null && a.enabled && a.inside(location)) return a;
        }
        return null;
    }
}
