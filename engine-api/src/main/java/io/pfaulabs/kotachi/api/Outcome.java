package io.pfaulabs.kotachi.api;

import java.io.Serializable;
import java.util.Objects;

/**
 * What a run produced.
 *
 * @param exitCode what the CLI would exit with: 0 clean, 1 findings, 2 a tool or build error
 * @param report the rendered report, in the requested format
 * @param messages what the CLI would print on stderr: notes, compiler errors, the error that stopped the run
 */
public record Outcome(int exitCode, String report, String messages) implements Serializable {
    private static final long serialVersionUID = 1L;

    public Outcome {
        Objects.requireNonNull(report, "report");
        Objects.requireNonNull(messages, "messages");
    }
}
