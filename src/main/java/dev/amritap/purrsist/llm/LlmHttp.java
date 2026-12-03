// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.llm;

import com.fasterxml.jackson.databind.JsonNode;
import dev.amritap.purrsist.internal.Json;
import dev.amritap.purrsist.spi.LlmClient.LlmException;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

/**
 * The HTTP part every LLM client shares: send a JSON request, retry what is worth
 * retrying, and turn everything else into an LlmException.
 *
 * Retried: 429 (rate limit), 5xx and network errors, with the given backoff, or longer
 * if the server says so in Retry-After (free tiers often ask for a few seconds). Not
 * retried: other 4xx, because the same request would be refused again. Either way
 * the run is only paused (LlmException), never failed: it can be resumed later.
 */
final class LlmHttp {

    private LlmHttp() {
    }

    /** Never wait longer than this on a server's say-so; past it the run is paused instead. */
    static final long MAX_WAIT_MILLIS = 60_000;

    static JsonNode postWithRetries(HttpClient http, HttpRequest request, String provider, long[] backoffMillis)
            throws LlmException {
        String lastProblem = "";
        for (int attempt = 0; attempt <= backoffMillis.length; attempt++) {
            String retryAfter = null;
            try {
                HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
                int code = response.statusCode();
                if (code == 200) {
                    try {
                        return Json.parse(response.body());
                    } catch (IllegalArgumentException e) {
                        throw new LlmException(provider + " answered with something that is not JSON: "
                                + snippet(response.body()), e);
                    }
                }
                lastProblem = "HTTP " + code + ": " + snippet(response.body());
                retryAfter = response.headers().firstValue("Retry-After").orElse(null);
                if (code != 429 && code < 500) {
                    throw new LlmException(provider + " rejected the request, " + lastProblem);
                }
            } catch (IOException e) {
                lastProblem = "network error: " + e.getMessage();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new LlmException("Interrupted while calling " + provider, e);
            }
            if (attempt < backoffMillis.length) {
                try {
                    Thread.sleep(waitMillis(backoffMillis[attempt], retryAfter));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new LlmException("Interrupted while waiting to retry " + provider, e);
                }
            }
        }
        throw new LlmException(provider + " unavailable after retries, " + lastProblem);
    }

    /** The planned backoff, or the server's Retry-After (in seconds) if that is longer, capped. */
    static long waitMillis(long backoff, String retryAfter) {
        long asked = 0;
        if (retryAfter != null) {
            try {
                asked = (long) Math.ceil(Double.parseDouble(retryAfter.strip()) * 1000);
            } catch (NumberFormatException e) {
                asked = 0; // the HTTP-date form: rare for APIs, so the planned backoff is used
            }
        }
        return Math.min(MAX_WAIT_MILLIS, Math.max(backoff, asked));
    }

    /** One line of a response body for error messages. Provider error bodies never echo the key. */
    static String snippet(String body) {
        String oneLine = body == null ? "" : body.replaceAll("\\s+", " ");
        return oneLine.length() > 300 ? oneLine.substring(0, 300) + "..." : oneLine;
    }
}
