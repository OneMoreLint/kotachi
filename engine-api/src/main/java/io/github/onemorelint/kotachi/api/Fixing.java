package io.github.onemorelint.kotachi.api;

import java.io.Serializable;

/**
 * The options of a {@code kotachiFix} run, besides the {@link Request} it shares with {@code kotachiCheck}.
 *
 * @param dryRun report what would be fixed and put every file back
 * @param allowDirty fix a work tree with uncommitted changes
 */
public record Fixing(boolean dryRun, boolean allowDirty) implements Serializable {
    private static final long serialVersionUID = 1L;
}
