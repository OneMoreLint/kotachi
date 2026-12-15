package io.github.onemorelint.kotachi.api;

/**
 * The analyzer as the Gradle plugin calls it. The plugin loads the analyzer's jars in a class loader of
 * their own, which sees only this package of the plugin's, and instantiates {@link #IMPLEMENTATION}.
 */
public interface Engine {
    /** The class that implements this interface in the kotachi distribution; it has a public no-arg constructor. */
    String IMPLEMENTATION = "io.github.onemorelint.kotachi.GradleEngine";

    /**
     * Analyzes a build and renders the report. A build kotachi cannot check is an outcome too, not an exception.
     *
     * @param request the build and the run's settings
     * @return the report, the messages and the exit code the CLI would give
     */
    Outcome check(Request request);

    /**
     * Makes the mechanical changes the findings ask for, keeps those that compile, and renders what it did.
     *
     * @param request the build and the run's settings; its format and baseline to write are not used
     * @param fixing the options of the fix
     * @return the summary, the messages and the exit code the CLI would give
     */
    Outcome fix(Request request, Fixing fixing);
}
