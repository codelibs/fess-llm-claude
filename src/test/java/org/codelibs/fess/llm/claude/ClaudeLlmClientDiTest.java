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

import java.lang.reflect.Method;

import org.codelibs.fess.llm.AbstractLlmClient;
import org.codelibs.fess.unit.UnitFessTestCase;
import org.junit.jupiter.api.Test;

/**
 * Loads {@code fess_llm++.xml} the way Fess does and checks that the component resolves and that every
 * injectable prompt is set, so a renamed property or a broken OGNL string fails here and not at startup.
 */
public class ClaudeLlmClientDiTest extends UnitFessTestCase {

    @Override
    protected String prepareConfigFile() {
        return "test_llm_app.xml";
    }

    @Test
    public void test_componentResolvesWithAllPrompts() throws Exception {
        final ClaudeLlmClient client = getComponent("claudeLlmClient");
        assertEquals("claude", client.getName());
        final String[] getters = { "getSystemPrompt", "getIntentDetectionPrompt", "getUnclearIntentSystemPrompt",
                "getNoResultsSystemPrompt", "getDocumentNotFoundSystemPrompt", "getEvaluationPrompt", "getAnswerGenerationSystemPrompt",
                "getSummarySystemPrompt", "getFaqAnswerSystemPrompt", "getDirectAnswerSystemPrompt", "getQueryRegenerationPrompt",
                "getEvaluationSystemPrompt", "getIntentDetectionGuardPrompt", "getLanguageInstructionPrompt", "getSearchResultsGuardPrompt",
                "getReferenceDocumentsGuardPrompt" };
        for (final String getter : getters) {
            final Method method = AbstractLlmClient.class.getDeclaredMethod(getter);
            method.setAccessible(true);
            final String value = (String) method.invoke(client);
            assertTrue(value != null && !value.isBlank(), getter + " must be injected from fess_llm++.xml");
        }
    }
}
