package io.pfaulabs.kotachi.api;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * One {@code kotachiCheck} or {@code kotachiFix} run. The task's options, {@code profile} to {@code exclude}, are null when not
 * given; they override the settings as the CLI's flags override {@code kotachi.toml}.
 *
 * @param buildRoot the build's root directory
 * @param modelDir the directory the {@code kotachiModel} tasks wrote
 * @param settings the {@code kotachi { }} block, or null when it sets nothing and {@code kotachi.toml} applies
 * @param profile the rule profile option
 * @param only the rules to run, whatever the profile
 * @param ignore the rules to skip
 * @param exclude the Gradle projects to leave out
 * @param format {@code text}, {@code json} or {@code sarif}; null is {@code text}
 * @param baseline the absolute path of a baseline file whose findings to hide, or null
 * @param writeBaseline the absolute path of a file to record the findings in, or null
 */
public record Request(
    String buildRoot,
    String modelDir,
    Configuration settings,
    String profile,
    List<String> only,
    List<String> ignore,
    List<String> exclude,
    String format,
    String baseline,
    String writeBaseline
) implements Serializable {
    private static final long serialVersionUID = 1L;

    public Request {
        Objects.requireNonNull(buildRoot, "buildRoot");
        Objects.requireNonNull(modelDir, "modelDir");
        only = copyList(only);
        ignore = copyList(ignore);
        exclude = copyList(exclude);
    }

    // Gradle 8's configuration cache cannot deserialize List.copyOf() (ImmutableCollections$ListN).
    private static List<String> copyList(List<String> items) {
        return items == null ? null : Collections.unmodifiableList(new ArrayList<>(items));
    }
}
