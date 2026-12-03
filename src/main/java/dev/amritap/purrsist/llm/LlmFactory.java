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
            case "gemini" -> new GeminiClient(job.llm().path("model").asText(), requiredKey(job, "Gemini"));
            case "openai-compatible" -> {
                String baseUrl = job.llm().path("baseUrl").asText();
                String key = job.llmApiKeyEnv().isPresent() ? requiredKey(job, baseUrl) : null;
                yield new OpenAiCompatibleClient(baseUrl, job.llm().path("model").asText(), key);
            }
            default -> throw new IllegalArgumentException("Unknown llm.provider " + provider);
        };
    }

    private static String requiredKey(JobSpec job, String service) {
        String envName = job.llmApiKeyEnv().orElseThrow();
        String key = System.getenv(envName);
        if (key == null || key.isBlank()) {
            throw new IllegalStateException("Set the " + envName + " environment variable to your API key for "
                    + service + " (it is never stored in the job file)");
        }
        return key;
    }
}
