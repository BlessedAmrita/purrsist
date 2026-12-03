// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.llm;

import dev.amritap.purrsist.job.JobSpec;
import dev.amritap.purrsist.spi.LlmClient;

/** Builds the LLM client a job asked for. The API key comes from an environment variable, never the job file. */
public final class LlmFactory {

    private LlmFactory() {
    }

    public static LlmClient create(JobSpec job) {
        String provider = job.llm().path("provider").asText();
        return switch (provider) {
            case "scripted" -> new ScriptedSweepLlm(job.llm().path("sweep"));
            case "gemini" -> {
                String envName = job.llm().path("apiKeyEnv").asText("GEMINI_API_KEY");
                String key = System.getenv(envName);
                if (key == null || key.isBlank()) {
                    throw new IllegalStateException("Set the " + envName
                            + " environment variable to your Gemini API key (it is never stored in the job file)");
                }
                yield new GeminiClient(job.llm().path("model").asText(), key);
            }
            default -> throw new IllegalArgumentException("Unknown llm.provider " + provider);
        };
    }
}
