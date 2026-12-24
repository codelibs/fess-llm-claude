/*
 * Copyright 2012-2025 CodeLibs Project and the Others.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific language
 * governing permissions and limitations under the License.
 */
package org.codelibs.fess.llm.claude;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import org.apache.hc.client5.http.ConnectTimeoutException;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.ParseException;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codelibs.core.lang.StringUtil;
import org.codelibs.fess.exception.FessSystemException;
import org.codelibs.fess.llm.AbstractLlmClient;
import org.codelibs.fess.llm.LlmChatRequest;
import org.codelibs.fess.llm.LlmChatResponse;
import org.codelibs.fess.llm.LlmException;
import org.codelibs.fess.llm.LlmMessage;
import org.codelibs.fess.llm.LlmStreamCallback;
import org.codelibs.fess.llm.LlmUsage;
import org.codelibs.fess.util.ComponentUtil;
import org.codelibs.fess.util.CredentialUrlUtil;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * LLM client implementation for the Anthropic Messages API (Claude).
 *
 * <p>Both {@link #chat(LlmChatRequest)} and {@link #streamChat(LlmChatRequest, LlmStreamCallback)}
 * call {@code POST /v1/messages}. System messages are sent in the top-level {@code system} field,
 * as the Messages API has no {@code system} role inside {@code messages}.
 *
 * @author FessProject
 * @see <a href="https://docs.anthropic.com/en/api/messages">Anthropic Messages API</a>
 */
public class ClaudeLlmClient extends AbstractLlmClient {

    private static final Logger logger = LogManager.getLogger(ClaudeLlmClient.class);

    /** The name identifier for the Claude LLM client. */
    protected static final String NAME = "claude";

    /** The default API endpoint. */
    protected static final String DEFAULT_API_URL = "https://api.anthropic.com";

    /** The default Claude model: the fastest and cheapest of the current family. */
    protected static final String DEFAULT_MODEL = "claude-haiku-5-5";

    /** The default {@code anthropic-version} header value. */
    protected static final String DEFAULT_ANTHROPIC_VERSION = "2023-06-01";

    private static final String SSE_DATA_PREFIX = "data:";

    /** Upper bound for a server supplied {@code Retry-After}, so a chat request never stalls for minutes. */
    private static final long RETRY_AFTER_CAP_SECONDS = 60L;

    /**
     * Default constructor.
     */
    public ClaudeLlmClient() {
        // Default constructor
    }

    // --- Retry ---

    /**
     * Signal raised by a call body when the HTTP status is worth retrying. Never escapes the client.
     */
    static final class RetryableHttpException extends FessSystemException {
        private static final long serialVersionUID = 1L;

        final int statusCode;
        final long retryAfterSeconds;

        RetryableHttpException(final int statusCode, final String reason, final long retryAfterSeconds) {
            super("retryable http error: " + statusCode + " " + reason);
            this.statusCode = statusCode;
            this.retryAfterSeconds = retryAfterSeconds;
        }
    }

    /** One HTTP attempt. */
    @FunctionalInterface
    interface HttpCall<T> {
        T call() throws IOException, ParseException;
    }

    /**
     * Returns whether the status is retried: 429 (rate limit), 5xx gateway / server errors and
     * Anthropic's 529 ({@code overloaded_error}).
     *
     * @param statusCode the HTTP status code.
     * @return true when the call should be retried.
     */
    static boolean isRetryableStatus(final int statusCode) {
        return statusCode == 429 || statusCode == 500 || statusCode == 502 || statusCode == 503 || statusCode == 504 || statusCode == 529;
    }

    /**
     * Parses a {@code Retry-After} header given in seconds.
     *
     * @param value the raw header value, may be null.
     * @return the seconds (capped), or -1 when absent or not a non-negative integer.
     */
    static long parseRetryAfterSeconds(final String value) {
        if (value == null) {
            return -1L;
        }
        try {
            final long seconds = Long.parseLong(value.trim());
            return seconds < 0 ? -1L : Math.min(seconds, RETRY_AFTER_CAP_SECONDS);
        } catch (final NumberFormatException e) {
            return -1L;
        }
    }

    /**
     * Returns the maximum number of HTTP attempts (initial call plus retries) per call.
     * Configured via {@code rag.llm.claude.retry.max} (default {@code 3}).
     *
     * @return the maximum number of attempts.
     */
    protected int getRetryMaxAttempts() {
        return getConfigInt("retry.max", 3);
    }

    /**
     * Returns the base delay in milliseconds of the exponential backoff.
     * Configured via {@code rag.llm.claude.retry.base.delay.ms} (default {@code 2000}).
     *
     * @return the base delay in milliseconds.
     */
    protected long getRetryBaseDelayMs() {
        return Long.parseLong(getConfigString("retry.base.delay.ms", "2000"));
    }

    <T> T executeWithRetry(final String operation, final HttpCall<T> call, final LlmStreamCallback callback)
            throws IOException, ParseException {
        final int maxAttempts = Math.max(1, getRetryMaxAttempts());
        final long baseDelay = Math.max(0L, getRetryBaseDelayMs());
        for (int attempt = 1;; attempt++) {
            try {
                return call.call();
            } catch (final RetryableHttpException e) {
                if (attempt >= maxAttempts) {
                    logger.warn("[LLM:CLAUDE] {} retry exhausted. attempts={}, lastStatus={}", operation, attempt, e.statusCode);
                    // Keep the status-driven code (429 -> rate_limit, 5xx/529 -> service_unavailable).
                    throw new LlmException("Claude API retryable error: " + e.getMessage(), resolveErrorCode(e.statusCode), e);
                }
                sleepBackoff(operation, attempt, maxAttempts, baseDelay, e, callback);
            }
        }
    }

    private void sleepBackoff(final String operation, final int attempt, final int maxAttempts, final long baseDelay,
            final RetryableHttpException cause, final LlmStreamCallback callback) throws IOException {
        final long delayMs;
        if (cause.retryAfterSeconds >= 0L) {
            delayMs = cause.retryAfterSeconds * 1000L;
        } else {
            final long jitter = (long) (baseDelay * 0.2 * ThreadLocalRandom.current().nextDouble(-1.0, 1.0));
            delayMs = (long) (baseDelay * Math.pow(2, attempt - 1)) + jitter;
        }
        final long sleepMs = Math.max(0L, delayMs);
        logger.info("[LLM:CLAUDE] {} retrying. attempt={}/{}, status={}, sleepMs={}", operation, attempt, maxAttempts, cause.statusCode,
                sleepMs);
        if (callback != null) {
            try {
                callback.onRetry(operation, attempt, maxAttempts, sleepMs, cause);
            } catch (final Exception e) {
                logger.debug("[LLM:CLAUDE] onRetry callback threw. error={}", e.getMessage());
            }
        }
        try {
            Thread.sleep(sleepMs);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Retry interrupted", e);
        }
    }

    // --- Error handling ---

    @Override
    protected String resolveErrorCode(final int statusCode) {
        switch (statusCode) {
        case 500:
        case 504:
        case 529:
            return LlmException.ERROR_SERVICE_UNAVAILABLE;
        default:
            return super.resolveErrorCode(statusCode);
        }
    }

    /**
     * Maps the {@code error.type} of an Anthropic error body (or of a mid-stream {@code error} event)
     * to an {@link LlmException} error code.
     *
     * @param type the Anthropic error type, may be null.
     * @return the error code.
     */
    static String errorCodeForType(final String type) {
        if (type == null) {
            return LlmException.ERROR_UNKNOWN;
        }
        switch (type) {
        case "rate_limit_error":
            return LlmException.ERROR_RATE_LIMIT;
        case "authentication_error":
        case "permission_error":
            return LlmException.ERROR_AUTH;
        case "not_found_error":
            return LlmException.ERROR_MODEL_NOT_FOUND;
        case "timeout_error":
            return LlmException.ERROR_TIMEOUT;
        case "overloaded_error":
        case "api_error":
            return LlmException.ERROR_SERVICE_UNAVAILABLE;
        default:
            return LlmException.ERROR_UNKNOWN;
        }
    }

    /**
     * Renders an error response body as a single-line diagnostic: {@code type=...,message=...} when it
     * is the documented {@code {"type":"error","error":{...}}} envelope, otherwise the truncated body.
     *
     * @param errorBody the raw response body, may be null.
     * @return the diagnostic.
     */
    protected String extractErrorDetails(final String errorBody) {
        if (StringUtil.isBlank(errorBody)) {
            return "";
        }
        try {
            final JsonNode error = objectMapper.readTree(errorBody).path("error");
            if (error.isObject()) {
                return "type=" + error.path("type").asText("") + ",message=" + error.path("message").asText("");
            }
        } catch (final JacksonException e) {
            // not JSON (e.g. a gateway error page): fall through
        }
        return truncateForLog(errorBody.trim());
    }

    private static boolean isTimeout(final Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof InterruptedIOException || t instanceof ConnectTimeoutException) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    private LlmException toTransportException(final String message, final Exception e) {
        return new LlmException(message, isTimeout(e) ? LlmException.ERROR_TIMEOUT : LlmException.ERROR_CONNECTION, e);
    }

    // --- Availability ---

    @Override
    public String getName() {
        return NAME;
    }

    @Override
    protected boolean checkAvailabilityNow() {
        final String apiKey = getApiKey();
        if (StringUtil.isBlank(apiKey)) {
            logger.debug("[LLM:CLAUDE] Claude is not available. apiKey is blank");
            return false;
        }
        final String apiUrl = getApiUrl();
        if (StringUtil.isBlank(apiUrl)) {
            logger.debug("[LLM:CLAUDE] Claude is not available. apiUrl is blank");
            return false;
        }
        if (CredentialUrlUtil.hasUserInfo(apiUrl)) {
            logger.error("[LLM:CLAUDE] Claude is not available. {}", userInfoRejectedMessage());
            return false;
        }
        final String maskedUrl = CredentialUrlUtil.maskCredentialInUrl(apiUrl);
        try {
            final HttpGet request = new HttpGet(apiUrl + "/v1/models?limit=1");
            addAuthHeaders(request);
            try (var response = getHttpClient().execute(request)) {
                final int statusCode = response.getCode();
                final boolean available = statusCode >= 200 && statusCode < 300;
                if (logger.isDebugEnabled()) {
                    logger.debug("[LLM:CLAUDE] Claude availability check. url={}, statusCode={}, available={}", maskedUrl, statusCode,
                            available);
                }
                return available;
            }
        } catch (final Exception e) {
            if (logger.isDebugEnabled()) {
                logger.debug("[LLM:CLAUDE] Claude is not available. url={}, error={}", maskedUrl, e.getMessage());
            }
            return false;
        }
    }

    private String userInfoRejectedMessage() {
        return "Refusing the URL configured in " + getConfigPrefix() + ".api.url: its authority carries a userinfo credential, "
                + "which an http/https request URI must not contain. Remove it; the API is authenticated with the x-api-key header "
                + "built from " + getConfigPrefix() + ".api.key. The URL itself is omitted because it holds the credential.";
    }

    private void addAuthHeaders(final org.apache.hc.core5.http.HttpRequest request) {
        request.addHeader("x-api-key", getApiKey());
        request.addHeader("anthropic-version", getAnthropicVersion());
    }

    /**
     * Builds the POST request for {@code /v1/messages}. The configured URL never reaches a log or an
     * exception message: a credential in it is refused or masked.
     */
    private HttpPost createMessagesRequest(final String json) {
        final String apiUrl = getApiUrl();
        if (CredentialUrlUtil.hasUserInfo(apiUrl)) {
            throw new LlmException(userInfoRejectedMessage(), LlmException.ERROR_CONNECTION);
        }
        final HttpPost post;
        try {
            post = new HttpPost(apiUrl + "/v1/messages");
        } catch (final IllegalArgumentException e) {
            throw new LlmException(CredentialUrlUtil.invalidUrlException(getConfigPrefix() + ".api.url", e).getMessage(),
                    LlmException.ERROR_CONNECTION);
        }
        post.setEntity(new StringEntity(json, ContentType.APPLICATION_JSON));
        addAuthHeaders(post);
        return post;
    }

    private String readErrorBody(final org.apache.hc.core5.http.ClassicHttpResponse response) {
        if (response.getEntity() == null) {
            return "";
        }
        try {
            return EntityUtils.toString(response.getEntity());
        } catch (final IOException | ParseException e) {
            return "";
        }
    }

    /**
     * Turns a non-2xx response into the exception the call body throws: a retry signal for retryable
     * statuses, an {@link LlmException} otherwise.
     */
    private RuntimeException toStatusException(final org.apache.hc.core5.http.ClassicHttpResponse response, final String maskedUrl,
            final String errorBody) {
        final int statusCode = response.getCode();
        logger.warn("[LLM:CLAUDE] API error. url={}, statusCode={}, message={}, error={}", maskedUrl, statusCode,
                response.getReasonPhrase(), extractErrorDetails(errorBody));
        if (isRetryableStatus(statusCode)) {
            final var header = response.getFirstHeader("Retry-After");
            return new RetryableHttpException(statusCode, response.getReasonPhrase(),
                    parseRetryAfterSeconds(header != null ? header.getValue() : null));
        }
        return new LlmException("Claude API error: " + statusCode + " " + response.getReasonPhrase(), resolveErrorCode(statusCode));
    }

    // --- chat ---

    @Override
    public LlmChatResponse chat(final LlmChatRequest request) {
        final String maskedUrl = CredentialUrlUtil.maskCredentialInUrl(getApiUrl() + "/v1/messages");
        final Map<String, Object> requestBody = buildRequestBody(request, false);
        final long startTime = System.currentTimeMillis();
        if (logger.isDebugEnabled()) {
            logger.debug("[LLM:CLAUDE] Sending chat request. url={}, model={}, messageCount={}", maskedUrl, requestBody.get("model"),
                    request.getMessages().size());
        }
        try {
            final HttpPost httpRequest = createMessagesRequest(objectMapper.writeValueAsString(requestBody));
            return executeWithRetry("chat", () -> {
                try (var response = getHttpClient().execute(httpRequest)) {
                    if (response.getCode() < 200 || response.getCode() >= 300) {
                        throw toStatusException(response, maskedUrl, readErrorBody(response));
                    }
                    final String body = response.getEntity() != null ? EntityUtils.toString(response.getEntity()) : "";
                    final JsonNode json = objectMapper.readTree(body);
                    if (!json.isObject()) {
                        throw new LlmException("Invalid response from Claude API", LlmException.ERROR_INVALID_RESPONSE);
                    }
                    final StringBuilder text = new StringBuilder();
                    for (final JsonNode block : json.path("content")) {
                        if ("text".equals(block.path("type").asText()) && block.hasNonNull("text")) {
                            text.append(block.get("text").asText());
                        }
                    }
                    final LlmChatResponse chatResponse = new LlmChatResponse(text.toString());
                    chatResponse.setModel(json.path("model").asText(null));
                    final String stopReason = json.path("stop_reason").asText(null);
                    chatResponse.setFinishReason(stopReason);
                    final UsageTotals usage = new UsageTotals();
                    usage.merge(json.path("usage"));
                    chatResponse.setPromptTokens(usage.promptTokens());
                    chatResponse.setCompletionTokens(usage.outputTokens);
                    chatResponse.setTotalTokens(usage.totalTokens());
                    logger.info(
                            "[LLM:CLAUDE] Chat response received. model={}, id={}, promptTokens={}, completionTokens={}, "
                                    + "stopReason={}, contentLength={}, elapsedTime={}ms",
                            chatResponse.getModel(), json.path("id").asText(null), chatResponse.getPromptTokens(),
                            chatResponse.getCompletionTokens(), stopReason, text.length(), System.currentTimeMillis() - startTime);
                    if (isAbnormalStopReason(stopReason)) {
                        logger.warn("[LLM:CLAUDE] Chat finished abnormally. id={}, stopReason={}, completionTokens={}, model={}",
                                json.path("id").asText(null), stopReason, chatResponse.getCompletionTokens(), chatResponse.getModel());
                    }
                    return chatResponse;
                }
            }, null);
        } catch (final LlmException e) {
            throw e;
        } catch (final JacksonException e) {
            throw new LlmException("Invalid response from Claude API", LlmException.ERROR_INVALID_RESPONSE, e);
        } catch (final Exception e) {
            logger.warn("[LLM:CLAUDE] Failed to call Claude API. url={}, error={}", maskedUrl, e.getMessage());
            throw toTransportException("Failed to call Claude API", e);
        }
    }

    // --- streamChat ---

    @Override
    public void streamChat(final LlmChatRequest request, final LlmStreamCallback callback) {
        final String maskedUrl = CredentialUrlUtil.maskCredentialInUrl(getApiUrl() + "/v1/messages");
        final Map<String, Object> requestBody = buildRequestBody(request, true);
        final long startTime = System.currentTimeMillis();
        if (logger.isDebugEnabled()) {
            logger.debug("[LLM:CLAUDE] Starting streaming chat request. url={}, model={}, messageCount={}", maskedUrl,
                    requestBody.get("model"), request.getMessages().size());
        }
        try {
            final HttpPost httpRequest = createMessagesRequest(objectMapper.writeValueAsString(requestBody));
            executeWithRetry("streamChat", () -> {
                try (var response = getHttpClient().execute(httpRequest)) {
                    if (response.getCode() < 200 || response.getCode() >= 300) {
                        throw toStatusException(response, maskedUrl, readErrorBody(response));
                    }
                    if (response.getEntity() == null) {
                        throw new LlmException("Empty response from Claude API", LlmException.ERROR_INVALID_RESPONSE);
                    }
                    readStream(httpRequest, response.getEntity().getContent(), callback, startTime);
                    return null;
                }
            }, callback);
        } catch (final LlmException e) {
            callback.onError(e);
            throw e;
        } catch (final IOException | ParseException e) {
            // Runtime exceptions, such as the one the callback throws when the client disconnected, propagate unchanged.
            logger.warn("[LLM:CLAUDE] Failed to stream from Claude API. url={}, error={}", maskedUrl, e.getMessage());
            final LlmException llm = toTransportException("Failed to stream from Claude API", e);
            callback.onError(llm);
            throw llm;
        }
    }

    /**
     * Consumes a Messages API server-sent-event stream. Text deltas are forwarded as chunks, the
     * terminal {@code message_stop} sends the {@code done} chunk and the usage, an {@code error} event
     * or a stream that ends before {@code message_stop} raises an {@link LlmException}. A data line that
     * is not valid JSON is skipped with a warning.
     */
    private void readStream(final HttpPost httpRequest, final java.io.InputStream in, final LlmStreamCallback callback,
            final long startTime) throws IOException {
        int chunkCount = 0;
        int eventCount = 0;
        long firstChunkMs = 0;
        String messageId = null;
        String model = null;
        String stopReason = null;
        boolean stopped = false;
        final UsageTotals usage = new UsageTotals();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            try {
                while (!stopped && (line = reader.readLine()) != null) {
                    if (!line.startsWith(SSE_DATA_PREFIX)) {
                        continue; // "event:" lines, SSE comments and blank separators
                    }
                    final String data = line.substring(SSE_DATA_PREFIX.length()).trim();
                    if (data.isEmpty()) {
                        continue;
                    }
                    final JsonNode event;
                    try {
                        event = objectMapper.readTree(data);
                    } catch (final JacksonException e) {
                        logger.warn("[LLM:CLAUDE] Failed to parse streaming event. data={}", truncateForLog(data));
                        continue;
                    }
                    eventCount++;
                    switch (event.path("type").asText("")) {
                    case "message_start": {
                        final JsonNode message = event.path("message");
                        messageId = message.path("id").asText(messageId);
                        model = message.path("model").asText(model);
                        usage.merge(message.path("usage"));
                        break;
                    }
                    case "content_block_delta": {
                        final JsonNode delta = event.path("delta");
                        if ("text_delta".equals(delta.path("type").asText()) && delta.hasNonNull("text")) {
                            final String text = delta.get("text").asText();
                            if (!text.isEmpty()) {
                                if (chunkCount == 0) {
                                    firstChunkMs = System.currentTimeMillis() - startTime;
                                }
                                chunkCount++;
                                callback.onChunk(text, false);
                            }
                        }
                        break;
                    }
                    case "message_delta":
                        stopReason = event.path("delta").path("stop_reason").asText(stopReason);
                        usage.merge(event.path("usage"));
                        break;
                    case "message_stop":
                        stopped = true;
                        break;
                    case "error": {
                        final JsonNode error = event.path("error");
                        final String type = error.path("type").asText(null);
                        logger.warn("[LLM:CLAUDE] Stream error event. id={}, type={}, message={}", messageId, type,
                                truncateForLog(error.path("message").asText("")));
                        throw new LlmException("Claude API stream error: " + type, errorCodeForType(type));
                    }
                    default:
                        break; // ping, content_block_start/stop, thinking and tool deltas
                    }
                }
            } catch (final IOException | RuntimeException e) {
                // Closing the reader would otherwise read the rest of the answer to its end (HttpCore drains an
                // unfinished entity to reuse the connection), keeping this thread and its concurrency permit busy
                // on an answer nobody will read.
                httpRequest.cancel();
                throw e;
            }
        }
        if (!stopped) {
            logger.warn("[LLM:CLAUDE] Stream ended before message_stop. id={}, chunkCount={}, eventCount={}", messageId, chunkCount,
                    eventCount);
            throw new LlmException("Claude API stream ended before message_stop", LlmException.ERROR_INVALID_RESPONSE);
        }
        callback.onChunk("", true);
        logger.info(
                "[LLM:CLAUDE] Stream completed. id={}, model={}, chunkCount={}, eventCount={}, firstChunkMs={}, elapsedTime={}ms, "
                        + "stopReason={}, promptTokens={}, completionTokens={}",
                messageId, model, chunkCount, eventCount, firstChunkMs, System.currentTimeMillis() - startTime, stopReason,
                usage.promptTokens(), usage.outputTokens);
        if (isAbnormalStopReason(stopReason)) {
            logger.warn("[LLM:CLAUDE] Stream finished abnormally. id={}, stopReason={}, completionTokens={}, model={}", messageId,
                    stopReason, usage.outputTokens, model);
        }
        final LlmUsage llmUsage = new LlmUsage(usage.promptTokens(), usage.outputTokens, usage.totalTokens(), model);
        if (!llmUsage.isEmpty()) {
            callback.onUsage(llmUsage);
        }
    }

    /**
     * Token counters of a response. The prompt side adds the cache read / creation counters to
     * {@code input_tokens}, which count only the uncached remainder. A later {@code message_delta}
     * carries cumulative values, so a field present in a later usage object replaces the earlier one.
     */
    private static final class UsageTotals {
        Integer inputTokens;
        Integer cacheCreationTokens;
        Integer cacheReadTokens;
        Integer outputTokens;

        void merge(final JsonNode usage) {
            if (usage == null || !usage.isObject()) {
                return;
            }
            inputTokens = intOr(usage, "input_tokens", inputTokens);
            cacheCreationTokens = intOr(usage, "cache_creation_input_tokens", cacheCreationTokens);
            cacheReadTokens = intOr(usage, "cache_read_input_tokens", cacheReadTokens);
            outputTokens = intOr(usage, "output_tokens", outputTokens);
        }

        private static Integer intOr(final JsonNode node, final String field, final Integer fallback) {
            return node.hasNonNull(field) && node.get(field).isNumber() ? Integer.valueOf(node.get(field).asInt()) : fallback;
        }

        Integer promptTokens() {
            if (inputTokens == null && cacheCreationTokens == null && cacheReadTokens == null) {
                return null;
            }
            return nz(inputTokens) + nz(cacheCreationTokens) + nz(cacheReadTokens);
        }

        Integer totalTokens() {
            final Integer prompt = promptTokens();
            return prompt == null && outputTokens == null ? null : nz(prompt) + nz(outputTokens);
        }

        private static int nz(final Integer value) {
            return value != null ? value : 0;
        }
    }

    /**
     * Returns whether the {@code stop_reason} is anything but a normal completion
     * ({@code end_turn}, {@code stop_sequence}). {@code max_tokens} (truncation) and {@code refusal}
     * are the cases operators need to see.
     *
     * @param stopReason the stop reason, may be null.
     * @return true when it should be reported at WARN.
     */
    static boolean isAbnormalStopReason(final String stopReason) {
        return !StringUtil.isBlank(stopReason) && !"end_turn".equals(stopReason) && !"stop_sequence".equals(stopReason);
    }

    // --- request body ---

    /**
     * Resolves the model a request runs against: the per-request model when set, otherwise the
     * configured {@code rag.llm.claude.model}.
     *
     * @param request the chat request.
     * @return the model id.
     */
    protected String resolveModel(final LlmChatRequest request) {
        return StringUtil.isBlank(request.getModel()) ? getModel() : request.getModel();
    }

    /**
     * Builds the Messages API request body. {@code system} messages are joined into the top-level
     * {@code system} field; the remaining messages keep their order, and a message with blank content
     * is dropped because the API rejects empty text blocks. {@code temperature} is sent only when it
     * was configured explicitly, since the current Claude models reject non-default sampling values.
     *
     * @param request the chat request.
     * @param stream whether to stream the response.
     * @return the request body.
     */
    protected Map<String, Object> buildRequestBody(final LlmChatRequest request, final boolean stream) {
        final Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", resolveModel(request));
        body.put("max_tokens", request.getMaxTokens() != null ? request.getMaxTokens().intValue() : getDefaultMaxTokens());

        final List<String> systemParts = new ArrayList<>();
        final List<Map<String, String>> messages = new ArrayList<>();
        for (final LlmMessage message : request.getMessages()) {
            if (StringUtil.isBlank(message.getContent())) {
                continue;
            }
            if (LlmMessage.ROLE_SYSTEM.equals(message.getRole())) {
                systemParts.add(message.getContent());
            } else {
                messages.add(convertMessage(message));
            }
        }
        if (!systemParts.isEmpty()) {
            body.put("system", String.join("\n\n", systemParts));
        }
        body.put("messages", messages);
        body.put("stream", stream);

        if (request.getTemperature() != null) {
            body.put("temperature", request.getTemperature());
        }
        final String thinking = getThinkingType();
        if (!StringUtil.isBlank(thinking)) {
            final Map<String, Object> thinkingConfig = new LinkedHashMap<>();
            thinkingConfig.put("type", thinking);
            body.put("thinking", thinkingConfig);
        }
        return body;
    }

    /**
     * Converts a message to the Messages API shape.
     *
     * @param message the message.
     * @return the {@code role} / {@code content} map.
     */
    protected Map<String, String> convertMessage(final LlmMessage message) {
        final Map<String, String> map = new LinkedHashMap<>();
        map.put("role", message.getRole());
        map.put("content", message.getContent());
        return map;
    }

    // --- configuration ---

    /**
     * Reads a String value under this client's config prefix through {@code getOrDefault}
     * ({@code fess_config.properties} plus the {@code -Dfess.config.*} override), the same channel as
     * every other {@code rag.llm.claude.*} key.
     *
     * @param keySuffix the key suffix appended to {@link #getConfigPrefix()} and a dot.
     * @param defaultValue the value returned when the key is absent.
     * @return the configured value.
     */
    protected String getConfigString(final String keySuffix, final String defaultValue) {
        return ComponentUtil.getFessConfig().getOrDefault(getConfigPrefix() + "." + keySuffix, defaultValue);
    }

    /**
     * Gets the Anthropic API key.
     *
     * @return the API key
     */
    protected String getApiKey() {
        return getConfigString("api.key", "");
    }

    /**
     * Gets the API base URL without a trailing slash.
     *
     * @return the API URL
     */
    protected String getApiUrl() {
        final String url = getConfigString("api.url", DEFAULT_API_URL);
        return url != null && url.endsWith("/") ? url.replaceAll("/+$", "") : url;
    }

    /**
     * Gets the {@code anthropic-version} header value.
     *
     * @return the API version
     */
    protected String getAnthropicVersion() {
        return getConfigString("anthropic.version", DEFAULT_ANTHROPIC_VERSION);
    }

    /**
     * Gets the {@code max_tokens} used when a request carries none. The Messages API requires it.
     *
     * @return the default max tokens
     */
    protected int getDefaultMaxTokens() {
        return getConfigInt("max.tokens", 4096);
    }

    /**
     * Gets the {@code thinking.type} sent with every request. Newer Claude models think by default and
     * the thinking tokens count against {@code max_tokens}, which would starve the small per-step
     * budgets of the RAG prompts, so the default is {@code disabled}, which {@code claude-haiku-5-5}
     * accepts. Anthropic's model documentation lists {@code between_tools} as the way to turn thinking
     * off on {@code claude-sonnet-5-5} only, and no way to turn it off on {@code claude-opus-5-5} or
     * {@code claude-fable-5-2}: for those use {@code adaptive}, or an empty value to send no
     * {@code thinking} field.
     *
     * @return the thinking type, or blank to omit the field.
     */
    protected String getThinkingType() {
        return getConfigString("thinking.type", "disabled");
    }

    @Override
    protected String getModel() {
        return getConfigString("model", DEFAULT_MODEL);
    }

    @Override
    protected int getTimeout() {
        return getConfigInt("timeout", 120000);
    }

    @Override
    protected String getConfigPrefix() {
        return "rag.llm.claude";
    }

    @Override
    protected int getAvailabilityCheckInterval() {
        return getConfigInt("availability.check.interval", 60);
    }

    @Override
    protected boolean isRagChatEnabled() {
        return Boolean.parseBoolean(ComponentUtil.getFessConfig().getOrDefault("rag.chat.enabled", "false"));
    }

    @Override
    protected String getLlmType() {
        return ComponentUtil.getFessConfig().getSystemProperty("rag.llm.name", "ollama");
    }

    @Override
    protected void applyPromptTypeParams(final LlmChatRequest request, final String promptType) {
        super.applyPromptTypeParams(request, promptType);
        applyDefaultParams(request, promptType);
    }

    /**
     * Applies the default {@code max_tokens} of a prompt type unless it was configured. The values are
     * sized for non-English (e.g. Japanese) answers. No default temperature is applied: the current
     * Claude models reject non-default sampling parameters, so it is sent only when configured through
     * {@code rag.llm.claude.<promptType>.temperature}.
     *
     * @param request the chat request.
     * @param promptType the prompt type (e.g. "intent", "answer").
     */
    protected void applyDefaultParams(final LlmChatRequest request, final String promptType) {
        if (request.getMaxTokens() != null) {
            return;
        }
        switch (promptType) {
        case "evaluation":
        case "queryregeneration":
            request.setMaxTokens(256);
            break;
        case "intent":
        case "unclear":
        case "noresults":
        case "docnotfound":
            request.setMaxTokens(512);
            break;
        case "direct":
        case "faq":
            request.setMaxTokens(2048);
            break;
        case "summary":
        case "searchsummary":
            request.setMaxTokens(4096);
            break;
        case "answer":
            request.setMaxTokens(8192);
            break;
        default:
            break;
        }
    }

    @Override
    protected int getContextMaxChars(final String promptType) {
        final String configValue =
                ComponentUtil.getFessConfig().getOrDefault(getConfigPrefix() + "." + promptType + ".context.max.chars", null);
        if (configValue != null) {
            final int value = Integer.parseInt(configValue);
            if (value > 0) {
                return value;
            }
            logger.warn("Invalid context max chars for promptType={}: {}. Using default.", promptType, value);
        }
        switch (promptType) {
        case "answer":
        case "summary":
            return 16000;
        default:
            return 10000;
        }
    }

    @Override
    protected int getEvaluationMaxRelevantDocs() {
        return getConfigInt("chat.evaluation.max.relevant.docs", 3);
    }

    @Override
    protected int getEvaluationDescriptionMaxChars() {
        return getConfigInt("chat.evaluation.description.max.chars", 500);
    }

    @Override
    protected int getHistoryMaxChars() {
        return getConfigInt("history.max.chars", 10000);
    }

    @Override
    protected int getIntentHistoryMaxMessages() {
        return getConfigInt("intent.history.max.messages", 10);
    }

    @Override
    protected int getIntentHistoryMaxChars() {
        return getConfigInt("intent.history.max.chars", 5000);
    }

    @Override
    public int getHistoryAssistantMaxChars() {
        return getConfigInt("history.assistant.max.chars", 1000);
    }

    @Override
    public int getHistoryAssistantSummaryMaxChars() {
        return getConfigInt("history.assistant.summary.max.chars", 1000);
    }

}
