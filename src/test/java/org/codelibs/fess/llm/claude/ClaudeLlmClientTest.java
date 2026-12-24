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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.codelibs.fess.llm.LlmChatRequest;
import org.codelibs.fess.llm.LlmChatResponse;
import org.codelibs.fess.llm.LlmException;
import org.codelibs.fess.llm.LlmStreamCallback;
import org.codelibs.fess.llm.LlmUsage;
import org.codelibs.fess.unit.UnitFessTestCase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

public class ClaudeLlmClientTest extends UnitFessTestCase {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private TestableClaudeLlmClient client;
    private MockWebServer mockServer;

    @Override
    protected void setUp(final TestInfo testInfo) throws Exception {
        super.setUp(testInfo);
        client = new TestableClaudeLlmClient();
        mockServer = new MockWebServer();
        mockServer.start();
    }

    @Override
    protected void tearDown(final TestInfo testInfo) throws Exception {
        if (client != null) {
            client.destroy();
        }
        if (mockServer != null) {
            mockServer.shutdown();
        }
        super.tearDown(testInfo);
    }

    private void setupClientForMockServer() {
        final String baseUrl = mockServer.url("").toString();
        client.apiUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        client.apiKey = "sk-ant-test";
        client.init();
    }

    private static MockResponse json(final int code, final String body) {
        return new MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body);
    }

    private static MockResponse sse(final String... events) {
        final StringBuilder sb = new StringBuilder();
        for (final String e : events) {
            sb.append(e).append("\n\n");
        }
        return new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sb.toString());
    }

    private static String event(final String type, final String data) {
        return "event: " + type + "\ndata: " + data;
    }

    private static final String MESSAGE_START = event("message_start",
            "{\"type\":\"message_start\",\"message\":{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\",\"content\":[],"
                    + "\"model\":\"claude-haiku-5-5\",\"usage\":{\"input_tokens\":25,\"cache_read_input_tokens\":5,\"output_tokens\":1}}}");

    private static String delta(final String text) {
        return event("content_block_delta",
                "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"" + text + "\"}}");
    }

    private static final String MESSAGE_DELTA = event("message_delta",
            "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":15}}");

    private static final String MESSAGE_STOP = event("message_stop", "{\"type\":\"message_stop\"}");

    private static final String OK_BODY = "{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"claude-haiku-5-5\","
            + "\"content\":[{\"type\":\"thinking\",\"thinking\":\"hmm\"},{\"type\":\"text\",\"text\":\"Hello\"},{\"type\":\"text\",\"text\":\" world\"}],"
            + "\"stop_reason\":\"end_turn\",\"usage\":{\"input_tokens\":10,\"cache_creation_input_tokens\":2,\"cache_read_input_tokens\":3,\"output_tokens\":7}}";

    private static class Recorder implements LlmStreamCallback {
        final StringBuilder text = new StringBuilder();
        final List<Boolean> doneFlags = new ArrayList<>();
        final List<Throwable> errors = new ArrayList<>();
        final List<Integer> retries = new ArrayList<>();
        LlmUsage usage;

        @Override
        public void onChunk(final String chunk, final boolean done) {
            text.append(chunk);
            doneFlags.add(done);
        }

        @Override
        public void onError(final Throwable error) {
            errors.add(error);
        }

        @Override
        public void onRetry(final String operation, final int attempt, final int maxAttempts, final long sleepMs, final Throwable cause) {
            retries.add(attempt);
        }

        @Override
        public void onUsage(final LlmUsage usage) {
            this.usage = usage;
        }
    }

    private LlmException assertChatFails(final LlmChatRequest request) {
        try {
            client.chat(request);
        } catch (final LlmException e) {
            return e;
        }
        fail("expected LlmException");
        return null;
    }

    private LlmChatRequest userRequest() {
        return new LlmChatRequest().addUserMessage("hi");
    }

    // --- basics ---

    @Test
    public void test_getName() {
        assertEquals("claude", client.getName());
    }

    @Test
    public void test_isAvailable_noApiKey() {
        client.apiKey = "";
        assertFalse(client.isAvailable());
    }

    @Test
    public void test_isAvailable_valid_sendsAuthHeaders() throws Exception {
        mockServer.enqueue(json(200, "{\"data\":[]}"));
        setupClientForMockServer();
        assertTrue(client.isAvailable());
        final RecordedRequest r = mockServer.takeRequest(1, TimeUnit.SECONDS);
        assertEquals("GET", r.getMethod());
        assertTrue(r.getPath().startsWith("/v1/models"), "path=" + r.getPath());
        assertEquals("sk-ant-test", r.getHeader("x-api-key"));
        assertEquals("2023-06-01", r.getHeader("anthropic-version"));
    }

    @Test
    public void test_isAvailable_unauthorized() throws Exception {
        mockServer.enqueue(json(401, "{}"));
        setupClientForMockServer();
        assertFalse(client.isAvailable());
    }

    @Test
    public void test_isAvailable_refusesUserInfoUrl() {
        client.apiKey = "sk-ant-test";
        client.apiUrl = "https://user:secret@api.anthropic.com";
        assertFalse(client.isAvailable());
    }

    // --- request body ---

    @Test
    public void test_buildRequestBody_systemGoesToTopLevelField() throws Exception {
        final LlmChatRequest request = new LlmChatRequest().addSystemMessage("be brief")
                .addSystemMessage("answer in Japanese")
                .addUserMessage("q1")
                .addAssistantMessage("a1")
                .addUserMessage("q2")
                .setMaxTokens(300);
        final JsonNode body = MAPPER.readTree(MAPPER.writeValueAsString(client.buildRequestBody(request, true)));
        assertEquals("claude-haiku-5-5", body.get("model").asText());
        assertEquals(300, body.get("max_tokens").asInt());
        assertEquals("be brief\n\nanswer in Japanese", body.get("system").asText());
        assertTrue(body.get("stream").asBoolean());
        assertEquals(3, body.get("messages").size());
        assertEquals("user", body.get("messages").get(0).get("role").asText());
        assertEquals("assistant", body.get("messages").get(1).get("role").asText());
        assertEquals("q2", body.get("messages").get(2).get("content").asText());
    }

    @Test
    public void test_buildRequestBody_defaults() throws Exception {
        final JsonNode body = MAPPER.readTree(MAPPER.writeValueAsString(client.buildRequestBody(userRequest(), false)));
        assertFalse(body.get("stream").asBoolean());
        assertFalse(body.has("system"));
        assertFalse(body.has("temperature"), "no sampling parameter unless configured");
        assertEquals(4096, body.get("max_tokens").asInt());
        assertEquals("disabled", body.get("thinking").get("type").asText());
    }

    @Test
    public void test_buildRequestBody_temperatureThinkingAndModelOverrides() throws Exception {
        client.thinkingType = "";
        final LlmChatRequest request = userRequest().setTemperature(0.2).setModel("claude-sonnet-5-5");
        final JsonNode body = MAPPER.readTree(MAPPER.writeValueAsString(client.buildRequestBody(request, false)));
        assertEquals("claude-sonnet-5-5", body.get("model").asText());
        assertTrue(Math.abs(body.get("temperature").asDouble() - 0.2) < 1e-9);
        assertFalse(body.has("thinking"));
    }

    @Test
    public void test_applyPromptTypeParams_searchsummaryBuildsTheSameRequestAsSummary() throws Exception {
        // "searchsummary" is the prompt type of Fess core's AI summary (POST /api/v2/search/summary).
        // A global max.tokens unlike the built-in one, so that a missing default shows in the body.
        client.defaultMaxTokens = 1000;
        final LlmChatRequest summary = userRequest();
        client.applyPromptTypeParams(summary, "summary");
        final LlmChatRequest searchSummary = userRequest();
        client.applyPromptTypeParams(searchSummary, "searchsummary");
        assertEquals(MAPPER.writeValueAsString(client.buildRequestBody(summary, true)),
                MAPPER.writeValueAsString(client.buildRequestBody(searchSummary, true)));
    }

    @Test
    public void test_buildRequestBody_dropsBlankMessages() throws Exception {
        final LlmChatRequest request = new LlmChatRequest().addUserMessage("q").addAssistantMessage("").addSystemMessage(" ");
        final JsonNode body = MAPPER.readTree(MAPPER.writeValueAsString(client.buildRequestBody(request, false)));
        assertEquals(1, body.get("messages").size());
        assertFalse(body.has("system"));
    }

    @Test
    public void test_applyDefaultParams_perPromptTypeAndExplicitWins() {
        final LlmChatRequest intent = new LlmChatRequest();
        client.applyDefaultParams(intent, "intent");
        assertEquals(512, intent.getMaxTokens());
        assertNull(intent.getTemperature(), "no default temperature");
        final LlmChatRequest answer = new LlmChatRequest();
        client.applyDefaultParams(answer, "answer");
        assertEquals(8192, answer.getMaxTokens());
        final LlmChatRequest explicit = new LlmChatRequest().setMaxTokens(99);
        client.applyDefaultParams(explicit, "answer");
        assertEquals(99, explicit.getMaxTokens());
    }

    // --- chat ---

    @Test
    public void test_chat_success() throws Exception {
        mockServer.enqueue(json(200, OK_BODY));
        setupClientForMockServer();

        final LlmChatResponse response = client.chat(new LlmChatRequest().addSystemMessage("sys").addUserMessage("hi").setMaxTokens(100));

        assertEquals("Hello world", response.getContent());
        assertEquals("end_turn", response.getFinishReason());
        assertEquals("claude-haiku-5-5", response.getModel());
        assertEquals(15, response.getPromptTokens());
        assertEquals(7, response.getCompletionTokens());
        assertEquals(22, response.getTotalTokens());

        final RecordedRequest r = mockServer.takeRequest(1, TimeUnit.SECONDS);
        assertEquals("POST", r.getMethod());
        assertEquals("/v1/messages", r.getPath());
        assertEquals("sk-ant-test", r.getHeader("x-api-key"));
        assertEquals("2023-06-01", r.getHeader("anthropic-version"));
        assertTrue(r.getHeader("Content-Type").startsWith("application/json"));
        assertEquals(null, r.getHeader("Authorization"));
        final JsonNode body = MAPPER.readTree(r.getBody().readUtf8());
        assertEquals("sys", body.get("system").asText());
        assertEquals(100, body.get("max_tokens").asInt());
        assertFalse(body.get("stream").asBoolean());
    }

    @Test
    public void test_chat_customAnthropicVersionHeader() throws Exception {
        client.anthropicVersion = "2099-01-01";
        mockServer.enqueue(json(200, OK_BODY));
        setupClientForMockServer();
        client.chat(userRequest());
        assertEquals("2099-01-01", mockServer.takeRequest(1, TimeUnit.SECONDS).getHeader("anthropic-version"));
    }

    @Test
    public void test_chat_unauthorized_authError_noRetry() throws Exception {
        mockServer
                .enqueue(json(401, "{\"type\":\"error\",\"error\":{\"type\":\"authentication_error\",\"message\":\"invalid x-api-key\"}}"));
        setupClientForMockServer();
        assertEquals(LlmException.ERROR_AUTH, assertChatFails(userRequest()).getErrorCode());
        assertEquals(1, mockServer.getRequestCount());
    }

    @Test
    public void test_chat_forbidden_authError() throws Exception {
        mockServer.enqueue(json(403, "{}"));
        setupClientForMockServer();
        assertEquals(LlmException.ERROR_AUTH, assertChatFails(userRequest()).getErrorCode());
    }

    @Test
    public void test_chat_rateLimit_retriesThenReportsRateLimit() throws Exception {
        client.retryMax = 3;
        for (int i = 0; i < 3; i++) {
            mockServer.enqueue(json(429, "{\"type\":\"error\",\"error\":{\"type\":\"rate_limit_error\",\"message\":\"slow down\"}}"));
        }
        setupClientForMockServer();
        assertEquals(LlmException.ERROR_RATE_LIMIT, assertChatFails(userRequest()).getErrorCode());
        assertEquals(3, mockServer.getRequestCount());
    }

    @Test
    public void test_chat_rateLimit_thenSuccess_honorsRetryAfter() throws Exception {
        mockServer.enqueue(json(429, "{}").setHeader("Retry-After", "0"));
        mockServer.enqueue(json(200, OK_BODY));
        setupClientForMockServer();
        assertEquals("Hello world", client.chat(userRequest()).getContent());
        assertEquals(2, mockServer.getRequestCount());
    }

    @Test
    public void test_chat_overloaded529_serviceUnavailable() throws Exception {
        client.retryMax = 2;
        mockServer.enqueue(json(529, "{\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"Overloaded\"}}"));
        mockServer.enqueue(json(529, "{}"));
        setupClientForMockServer();
        assertEquals(LlmException.ERROR_SERVICE_UNAVAILABLE, assertChatFails(userRequest()).getErrorCode());
        assertEquals(2, mockServer.getRequestCount());
    }

    @Test
    public void test_chat_serverError500_serviceUnavailable() throws Exception {
        client.retryMax = 1;
        mockServer.enqueue(json(500, "{}"));
        setupClientForMockServer();
        assertEquals(LlmException.ERROR_SERVICE_UNAVAILABLE, assertChatFails(userRequest()).getErrorCode());
    }

    @Test
    public void test_chat_requestTimeout408_timeout() throws Exception {
        mockServer.enqueue(json(408, "{}"));
        setupClientForMockServer();
        assertEquals(LlmException.ERROR_TIMEOUT, assertChatFails(userRequest()).getErrorCode());
        assertEquals(1, mockServer.getRequestCount());
    }

    @Test
    public void test_chat_badRequest_notRetried() throws Exception {
        mockServer.enqueue(json(400, "{\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\",\"message\":\"bad\"}}"));
        setupClientForMockServer();
        assertEquals(LlmException.ERROR_UNKNOWN, assertChatFails(userRequest()).getErrorCode());
        assertEquals(1, mockServer.getRequestCount());
    }

    @Test
    public void test_chat_unknownModel404_modelNotFound() throws Exception {
        mockServer.enqueue(json(404, "{}"));
        setupClientForMockServer();
        assertEquals(LlmException.ERROR_MODEL_NOT_FOUND, assertChatFails(userRequest()).getErrorCode());
    }

    @Test
    public void test_chat_malformedJson_invalidResponse() throws Exception {
        mockServer.enqueue(json(200, "{not json"));
        setupClientForMockServer();
        assertEquals(LlmException.ERROR_INVALID_RESPONSE, assertChatFails(userRequest()).getErrorCode());
    }

    @Test
    public void test_chat_socketTimeout_timeout() throws Exception {
        client.timeout = 300;
        mockServer.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
        setupClientForMockServer();
        assertEquals(LlmException.ERROR_TIMEOUT, assertChatFails(userRequest()).getErrorCode());
    }

    @Test
    public void test_chat_connectionRefused_connectionError() throws Exception {
        setupClientForMockServer();
        mockServer.shutdown();
        assertEquals(LlmException.ERROR_CONNECTION, assertChatFails(userRequest()).getErrorCode());
    }

    @Test
    public void test_chat_truncatedResponseStillReturned() throws Exception {
        mockServer.enqueue(json(200,
                "{\"model\":\"m\",\"content\":[{\"type\":\"text\",\"text\":\"cut\"}],\"stop_reason\":\"max_tokens\",\"usage\":{\"input_tokens\":1,\"output_tokens\":2}}"));
        setupClientForMockServer();
        final LlmChatResponse response = client.chat(userRequest());
        assertEquals("cut", response.getContent());
        assertEquals("max_tokens", response.getFinishReason());
    }

    // --- streamChat ---

    @Test
    public void test_streamChat_success() throws Exception {
        mockServer.enqueue(sse(MESSAGE_START,
                event("content_block_start",
                        "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}"),
                event("ping", "{\"type\":\"ping\"}"), delta("Hel"), delta("lo"),
                event("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}"), MESSAGE_DELTA, MESSAGE_STOP));
        setupClientForMockServer();
        final Recorder cb = new Recorder();

        client.streamChat(userRequest(), cb);

        assertEquals("Hello", cb.text.toString());
        assertEquals(List.of(false, false, true), cb.doneFlags);
        assertTrue(cb.errors.isEmpty());
        assertNotNull(cb.usage, "usage must be reported");
        assertEquals(30, cb.usage.promptTokens());
        assertEquals(15, cb.usage.completionTokens());
        assertEquals(45, cb.usage.totalTokens());
        assertEquals("claude-haiku-5-5", cb.usage.model());

        final RecordedRequest r = mockServer.takeRequest(1, TimeUnit.SECONDS);
        assertEquals("/v1/messages", r.getPath());
        assertEquals("sk-ant-test", r.getHeader("x-api-key"));
        assertTrue(MAPPER.readTree(r.getBody().readUtf8()).get("stream").asBoolean());
    }

    @Test
    public void test_streamChat_ignoresThinkingAndMalformedLine() throws Exception {
        mockServer.enqueue(sse(MESSAGE_START,
                event("content_block_delta",
                        "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"secret\"}}"),
                "data: {broken json", delta("ok"), MESSAGE_DELTA, MESSAGE_STOP));
        setupClientForMockServer();
        final Recorder cb = new Recorder();

        client.streamChat(userRequest(), cb);

        assertEquals("ok", cb.text.toString());
        assertTrue(cb.errors.isEmpty());
    }

    @Test
    public void test_streamChat_truncatedStream_invalidResponse() throws Exception {
        mockServer.enqueue(sse(MESSAGE_START, delta("partial")));
        setupClientForMockServer();
        final Recorder cb = new Recorder();

        try {
            client.streamChat(userRequest(), cb);
            fail("expected LlmException");
        } catch (final LlmException e) {
            assertEquals(LlmException.ERROR_INVALID_RESPONSE, e.getErrorCode());
        }
        assertEquals(1, cb.errors.size());
        assertFalse(cb.doneFlags.contains(true), "an incomplete stream must not be reported as done");
        assertNull(cb.usage);
    }

    @Test
    public void test_streamChat_callerAbortDoesNotDrainRemainingStream() throws Exception {
        // When the callback gives up (e.g. the browser closed the SSE connection), the rest of the answer
        // must not be read to its end: that holds the concurrency permit and the HTTP connection until the
        // API finishes generating an answer nobody will read.
        final List<String> events = new ArrayList<>();
        events.add(MESSAGE_START);
        for (int i = 0; i < 200; i++) {
            events.add(delta("chunk" + i));
        }
        events.add(MESSAGE_DELTA);
        events.add(MESSAGE_STOP);
        // ~40 KB at 512 bytes per 100 ms: reading it to the end takes several seconds.
        mockServer.enqueue(sse(events.toArray(new String[0])).throttleBody(512, 100, TimeUnit.MILLISECONDS));
        setupClientForMockServer();
        final IllegalStateException abort = new IllegalStateException("client disconnected");
        final Recorder cb = new Recorder() {
            @Override
            public void onChunk(final String chunk, final boolean done) {
                throw abort;
            }
        };

        final long start = System.currentTimeMillis();
        try {
            client.streamChat(userRequest(), cb);
            fail("expected the callback failure to surface");
        } catch (final IllegalStateException e) {
            // not wrapped: a cancelled request is not a connection error
            assertSame(abort, e);
        }
        final long elapsed = System.currentTimeMillis() - start;
        assertTrue(elapsed < 2500, "streamChat kept reading the abandoned stream for " + elapsed + "ms");
        assertEquals(1, mockServer.getRequestCount());
        assertTrue(cb.errors.isEmpty());
    }

    @Test
    public void test_streamChat_droppedStream_connectionError() throws Exception {
        mockServer.enqueue(sse(MESSAGE_START, delta("part"), MESSAGE_DELTA, MESSAGE_STOP)
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY));
        setupClientForMockServer();
        final Recorder cb = new Recorder();

        try {
            client.streamChat(userRequest(), cb);
            fail("expected LlmException");
        } catch (final LlmException e) {
            assertEquals(LlmException.ERROR_CONNECTION, e.getErrorCode());
        }
        assertEquals(1, cb.errors.size());
    }

    @Test
    public void test_streamChat_errorEvent_overloaded() throws Exception {
        mockServer.enqueue(sse(MESSAGE_START, delta("part"),
                event("error", "{\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"Overloaded\"}}")));
        setupClientForMockServer();
        final Recorder cb = new Recorder();

        try {
            client.streamChat(userRequest(), cb);
            fail("expected LlmException");
        } catch (final LlmException e) {
            assertEquals(LlmException.ERROR_SERVICE_UNAVAILABLE, e.getErrorCode());
        }
        assertEquals(1, cb.errors.size());
        assertTrue(mockServer.getRequestCount() == 1, "a failure after the body started is not retried");
    }

    @Test
    public void test_streamChat_errorEvent_rateLimit() throws Exception {
        mockServer.enqueue(sse(event("error", "{\"type\":\"error\",\"error\":{\"type\":\"rate_limit_error\",\"message\":\"x\"}}")));
        setupClientForMockServer();
        final Recorder cb = new Recorder();
        try {
            client.streamChat(userRequest(), cb);
            fail("expected LlmException");
        } catch (final LlmException e) {
            assertEquals(LlmException.ERROR_RATE_LIMIT, e.getErrorCode());
        }
    }

    @Test
    public void test_streamChat_unauthorized() throws Exception {
        mockServer.enqueue(json(401, "{}"));
        setupClientForMockServer();
        final Recorder cb = new Recorder();
        try {
            client.streamChat(userRequest(), cb);
            fail("expected LlmException");
        } catch (final LlmException e) {
            assertEquals(LlmException.ERROR_AUTH, e.getErrorCode());
        }
        assertEquals(1, cb.errors.size());
        assertEquals(1, mockServer.getRequestCount());
    }

    @Test
    public void test_streamChat_rateLimit429_retriesAndNotifiesOnRetry() throws Exception {
        client.retryMax = 3;
        mockServer.enqueue(json(429, "{}"));
        mockServer.enqueue(json(429, "{}"));
        mockServer.enqueue(sse(MESSAGE_START, delta("fine"), MESSAGE_DELTA, MESSAGE_STOP));
        setupClientForMockServer();
        final Recorder cb = new Recorder();

        client.streamChat(userRequest(), cb);

        assertEquals("fine", cb.text.toString());
        assertEquals(List.of(1, 2), cb.retries);
        assertEquals(3, mockServer.getRequestCount());
    }

    @Test
    public void test_streamChat_rateLimit429_exhausted() throws Exception {
        client.retryMax = 2;
        mockServer.enqueue(json(429, "{}"));
        mockServer.enqueue(json(429, "{}"));
        setupClientForMockServer();
        final Recorder cb = new Recorder();
        try {
            client.streamChat(userRequest(), cb);
            fail("expected LlmException");
        } catch (final LlmException e) {
            assertEquals(LlmException.ERROR_RATE_LIMIT, e.getErrorCode());
        }
        assertEquals(1, cb.errors.size());
    }

    @Test
    public void test_streamChat_socketTimeout_timeout() throws Exception {
        client.timeout = 300;
        mockServer.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
        setupClientForMockServer();
        final Recorder cb = new Recorder();
        try {
            client.streamChat(userRequest(), cb);
            fail("expected LlmException");
        } catch (final LlmException e) {
            assertEquals(LlmException.ERROR_TIMEOUT, e.getErrorCode());
        }
    }

    // --- static helpers ---

    @Test
    public void test_errorCodeForType() {
        assertEquals(LlmException.ERROR_RATE_LIMIT, ClaudeLlmClient.errorCodeForType("rate_limit_error"));
        assertEquals(LlmException.ERROR_AUTH, ClaudeLlmClient.errorCodeForType("authentication_error"));
        assertEquals(LlmException.ERROR_AUTH, ClaudeLlmClient.errorCodeForType("permission_error"));
        assertEquals(LlmException.ERROR_SERVICE_UNAVAILABLE, ClaudeLlmClient.errorCodeForType("overloaded_error"));
        assertEquals(LlmException.ERROR_SERVICE_UNAVAILABLE, ClaudeLlmClient.errorCodeForType("api_error"));
        assertEquals(LlmException.ERROR_UNKNOWN, ClaudeLlmClient.errorCodeForType("invalid_request_error"));
        assertEquals(LlmException.ERROR_UNKNOWN, ClaudeLlmClient.errorCodeForType(null));
    }

    @Test
    public void test_parseRetryAfterSeconds() {
        assertEquals(5L, ClaudeLlmClient.parseRetryAfterSeconds("5"));
        assertEquals(60L, ClaudeLlmClient.parseRetryAfterSeconds("3600"));
        assertEquals(-1L, ClaudeLlmClient.parseRetryAfterSeconds("Wed, 21 Oct 2026 07:28:00 GMT"));
        assertEquals(-1L, ClaudeLlmClient.parseRetryAfterSeconds(null));
    }

    @Test
    public void test_isAbnormalStopReason() {
        assertFalse(ClaudeLlmClient.isAbnormalStopReason(null));
        assertFalse(ClaudeLlmClient.isAbnormalStopReason("end_turn"));
        assertFalse(ClaudeLlmClient.isAbnormalStopReason("stop_sequence"));
        assertTrue(ClaudeLlmClient.isAbnormalStopReason("max_tokens"));
        assertTrue(ClaudeLlmClient.isAbnormalStopReason("refusal"));
    }

    // --- test double ---

    /** Points the client at the mock server and removes the dependency on a FessConfig lookup. */
    private static class TestableClaudeLlmClient extends ClaudeLlmClient {
        String apiKey = "";
        String apiUrl = "https://api.anthropic.com";
        String anthropicVersion = DEFAULT_ANTHROPIC_VERSION;
        String thinkingType = "disabled";
        int timeout = 30000;
        int retryMax = 3;
        int defaultMaxTokens = 4096;

        @Override
        protected String getApiKey() {
            return apiKey;
        }

        @Override
        protected String getApiUrl() {
            return apiUrl;
        }

        @Override
        protected String getAnthropicVersion() {
            return anthropicVersion;
        }

        @Override
        protected String getThinkingType() {
            return thinkingType;
        }

        @Override
        protected String getModel() {
            return DEFAULT_MODEL;
        }

        @Override
        protected int getTimeout() {
            return timeout;
        }

        @Override
        protected int getDefaultMaxTokens() {
            return defaultMaxTokens;
        }

        @Override
        protected int getRetryMaxAttempts() {
            return retryMax;
        }

        @Override
        protected long getRetryBaseDelayMs() {
            return 0L;
        }

        @Override
        protected String getLlmType() {
            return "claude";
        }

        @Override
        protected int getMaxConcurrentRequests() {
            return 5;
        }

        @Override
        protected int getAvailabilityCheckInterval() {
            return 3600;
        }

        @Override
        protected boolean isRagChatEnabled() {
            return false;
        }
    }
}
