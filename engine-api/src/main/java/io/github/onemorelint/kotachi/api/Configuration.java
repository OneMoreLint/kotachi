package io.github.onemorelint.kotachi.api;

import java.io.Serializable;
import java.util.List;
import java.util.Map;

/**
 * What {@code kotachi.toml} holds, from the {@code kotachi { }} block in settings. A null value is a
 * setting the block leaves out.
 *
 * @param profile the rule profile
 * @param only the rules to run, whatever the profile
 * @param ignore the rules to skip
 * @param exclude the Gradle projects to leave out
 * @param excludePaths globs of the files whose findings are dropped
 * @param rules for a rule, whether it runs on top of the profile
 */
public record Configuration(
    String profile,
    List<String> only,
    List<String> ignore,
    List<String> exclude,
    List<String> excludePaths,
    Map<String, Boolean> rules
) implements Serializable {
    private static final long serialVersionUID = 1L;
}
