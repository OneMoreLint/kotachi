package io.pfaulabs.kotachi.api;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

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
 * @param disableModels built-in library model packs to disable
 * @param modelFiles paths or globs of external TOML model files
 * @param metaAnnotations meta-annotation expansion mode ({@code all}, {@code project}, or {@code off})
 */
public record Configuration(
    String profile,
    List<String> only,
    List<String> ignore,
    List<String> exclude,
    List<String> excludePaths,
    Map<String, Boolean> rules,
    List<String> disableModels,
    List<String> modelFiles,
    String metaAnnotations
) implements Serializable {
    private static final long serialVersionUID = 1L;

    public Configuration {
        only = copyList(only);
        ignore = copyList(ignore);
        exclude = copyList(exclude);
        excludePaths = copyList(excludePaths);
        rules = rules == null ? null : Collections.unmodifiableMap(new TreeMap<>(rules));
        disableModels = copyList(disableModels);
        modelFiles = copyList(modelFiles);
    }

    // Gradle 8's configuration cache cannot deserialize List.copyOf() (ImmutableCollections$ListN).
    private static List<String> copyList(List<String> items) {
        return items == null ? null : Collections.unmodifiableList(new ArrayList<>(items));
    }
}
