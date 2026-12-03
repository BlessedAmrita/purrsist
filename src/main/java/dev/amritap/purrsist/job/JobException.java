// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.job;

import java.util.List;

/** The job file is invalid. Lists every problem at once, so the user can fix them all in one go. */
public class JobException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final List<String> problems;

    public JobException(List<String> problems) {
        super("Invalid job file:\n  - " + String.join("\n  - ", problems));
        this.problems = List.copyOf(problems);
    }

    public List<String> problems() {
        return problems;
    }
}
