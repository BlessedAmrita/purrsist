// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.job;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class JobLoaderTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private JobSpec load(String yaml) throws Exception {
        Path file = tmp.newFile("job.yaml").toPath();
        Files.writeString(file, yaml);
        return JobLoader.load(file);
    }

    private JobException loadExpectingProblems(String yaml) throws Exception {
        try {
            load(yaml);
            fail("expected JobException");
            return null;
        } catch (JobException e) {
            return e;
        }
    }

    @Test
    public void exampleJobsAreValid() {
        JobSpec toy = JobLoader.load(Path.of("examples/sweep/toy-sweep.yaml"));
        assertEquals("toy-lr-sweep", toy.name());
        assertTrue(toy.needsApproval("publish_report"));
        assertEquals(2, toy.budgets().maxRetriesPerTool());
        assertEquals(2000, toy.budgets().backoffFor(5)); // repeats the last value

        JobSpec gemini = JobLoader.load(Path.of("examples/sweep/gemini-sweep.yaml"));
        assertEquals("gemini", gemini.llm().path("provider").asText());

        JobSpec lab = JobLoader.load(Path.of("examples/cnn-sweep/cnn-sweep.yaml"));
        assertEquals(3600, lab.budgets().toolTimeoutSeconds());
    }

    @Test
    public void typoInKeyIsAnErrorNotIgnored() throws Exception {
        JobException e = loadExpectingProblems("""
                name: x
                goal: y
                tools: {summarize_results: {}}
                aproval: [summarize_results]
                budgets: {maxSteps: 1, maxTokens: 1, toolTimeoutSeconds: 1, maxRetriesPerTool: 0}
                llm: {provider: gemini, model: m}
                """);
        assertTrue(e.getMessage().contains("Unknown key 'aproval'"));
    }

    @Test
    public void reportsEveryProblemAtOnce() throws Exception {
        JobException e = loadExpectingProblems("""
                name: x
                tools:
                  delete_everything: {}
                approval: [publish_report]
                budgets: {maxSteps: 0, maxTokens: 1, toolTimeoutSeconds: 1, maxRetriesPerTool: 0}
                llm: {provider: gemini}
                """);
        assertTrue(e.problems().contains("'goal' is required"));
        assertTrue(e.problems().stream().anyMatch(p -> p.startsWith("Unknown tool 'delete_everything'")));
        assertTrue(e.problems().stream().anyMatch(p -> p.contains("not in 'tools'")));
        assertTrue(e.problems().stream().anyMatch(p -> p.contains("maxSteps")));
        assertTrue(e.problems().stream().anyMatch(p -> p.contains("llm.model is required")));
    }

    @Test
    public void scriptParametersMustHaveKnownTypes() throws Exception {
        JobException e = loadExpectingProblems("""
                name: x
                goal: y
                tools:
                  run_script:
                    scripts:
                      train:
                        command: [python3, t.py]
                        params: {lr: float}
                budgets: {maxSteps: 1, maxTokens: 1, toolTimeoutSeconds: 1, maxRetriesPerTool: 0}
                llm: {provider: gemini, model: m}
                """);
        assertTrue(e.getMessage().contains("parameter 'lr' has type 'float'"));
    }
}
