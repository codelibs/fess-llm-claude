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

import org.codelibs.fess.llm.LlmChatRequest;
import org.codelibs.fess.unit.UnitFessTestCase;
import org.junit.jupiter.api.Test;

/**
 * Pins the documented config keys, their defaults and their channel: every {@code rag.llm.claude.*}
 * key is read through the real {@code FessConfig} ({@code fess_config.properties} plus the
 * {@code -Dfess.config.*} override). {@link ClaudeLlmClientTest} overrides the getters, so it cannot
 * catch a renamed key or a changed default.
 *
 * <p>The container is one-time because a value read through the real {@code FessConfig} is memoized
 * for the lifetime of the container.
 */
public class ClaudeLlmClientConfigTest extends UnitFessTestCase {

    @Override
    protected boolean isUseOneTimeContainer() {
        return true;
    }

    @Test
    public void test_defaults() {
        final ClaudeLlmClient client = new ClaudeLlmClient();
        assertEquals("claude", client.getName());
        assertEquals("rag.llm.claude", client.getConfigPrefix());
        assertEquals("", client.getApiKey());
        assertEquals("https://api.anthropic.com", client.getApiUrl());
        assertEquals("claude-haiku-5-5", client.getModel());
        assertEquals(120000, client.getTimeout());
        assertEquals("2023-06-01", client.getAnthropicVersion());
        assertEquals(4096, client.getDefaultMaxTokens());
        assertEquals("disabled", client.getThinkingType());
        assertEquals(3, client.getRetryMaxAttempts());
    }

    @Test
    public void test_keysAreReadFromTheFessConfigChannel() {
        final String[][] planted = { { "api.key", "sk-ant-planted" }, { "api.url", "https://gateway.example/" },
                { "model", "claude-sonnet-5-5" }, { "timeout", "5000" }, { "anthropic.version", "2099-01-01" }, { "max.tokens", "777" },
                { "thinking.type", "between_tools" } };
        for (final String[] kv : planted) {
            System.setProperty("fess.config.rag.llm.claude." + kv[0], kv[1]);
        }
        try {
            final ClaudeLlmClient client = new ClaudeLlmClient();
            assertEquals("sk-ant-planted", client.getApiKey());
            // a trailing slash is stripped
            assertEquals("https://gateway.example", client.getApiUrl());
            assertEquals("claude-sonnet-5-5", client.getModel());
            assertEquals(5000, client.getTimeout());
            assertEquals("2099-01-01", client.getAnthropicVersion());
            assertEquals(777, client.getDefaultMaxTokens());
            assertEquals("between_tools", client.getThinkingType());
        } finally {
            for (final String[] kv : planted) {
                System.clearProperty("fess.config.rag.llm.claude." + kv[0]);
            }
        }
    }

    @Test
    public void test_summaryPromptType_defaults() {
        // Fess core's POST /api/v2/search/summary asks LlmClientManager#streamChatWithUsage for the
        // "searchsummary" prompt type, the chat's document summarization uses "summary"; both reach
        // applyPromptTypeParams.
        final ClaudeLlmClient client = new ClaudeLlmClient();
        for (final String promptType : new String[] { "summary", "searchsummary" }) {
            final LlmChatRequest request = new LlmChatRequest();
            client.applyPromptTypeParams(request, promptType);
            assertEquals(4096, request.getMaxTokens());
            assertNull(request.getTemperature(), "no default temperature");
        }
    }

    @Test
    public void test_summaryPromptType_configuredValues() {
        final String[][] planted = { { "summary.max.tokens", "1500" }, { "summary.temperature", "0.3" },
                { "searchsummary.max.tokens", "1200" }, { "searchsummary.temperature", "0.2" } };
        for (final String[] kv : planted) {
            System.setProperty("fess.config.rag.llm.claude." + kv[0], kv[1]);
        }
        try {
            final LlmChatRequest request = new LlmChatRequest();
            new ClaudeLlmClient().applyPromptTypeParams(request, "summary");
            assertEquals(1500, request.getMaxTokens());
            assertTrue(Math.abs(request.getTemperature() - 0.3) < 1e-9);

            final LlmChatRequest searchSummary = new LlmChatRequest();
            new ClaudeLlmClient().applyPromptTypeParams(searchSummary, "searchsummary");
            assertEquals(1200, searchSummary.getMaxTokens());
            assertTrue(Math.abs(searchSummary.getTemperature() - 0.2) < 1e-9);
        } finally {
            for (final String[] kv : planted) {
                System.clearProperty("fess.config.rag.llm.claude." + kv[0]);
            }
        }
    }
}
