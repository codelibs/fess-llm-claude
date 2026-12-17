# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

`fess-llm-claude` is a Fess plugin that integrates Anthropic Claude (Messages API) as an LLM backend for
Fess's RAG features. It has one production class, `ClaudeLlmClient`, extending `AbstractLlmClient` from the
core `fess` project. Provider name: `claude` (`rag.llm.name=claude`). Embeddings are out of scope.

## Build Commands

```bash
mvn formatter:format && mvn license:format
mvn test
mvn test -Dtest=ClaudeLlmClientTest#test_chat_success
mvn package
```

Java 21 is required. `fess-parent` and the matching `fess` jar (`15.11.0-SNAPSHOT`) must be in the local Maven
repository. Building the `fess` jar needs `mvn antrun:run` and a jar packaging switch - see the workspace
CLAUDE.md "Cross-repo Build Tips"; do it from a throwaway worktree, not by editing `repos/fess`.

## Architecture

- `ClaudeLlmClient#chat` / `#streamChat` both `POST {api.url}/v1/messages` with `x-api-key` and
  `anthropic-version` headers. `system` messages go to the top-level `system` field; blank messages are dropped
  (the API rejects empty text blocks).
- Streaming parses SSE `data:` lines by their JSON `type`: `message_start` (input usage, model),
  `content_block_delta` / `text_delta` (chunks), `message_delta` (stop reason, cumulative output usage),
  `message_stop` (done chunk, then `onUsage`), `error` (mapped by `errorCodeForType`). Thinking and tool deltas
  are ignored. A data line that is not JSON is skipped; a stream that ends without `message_stop` raises
  `invalid_response` and is never reported as done.
- Retry (`executeWithRetry`) covers 429/500/502/503/504/529 before the body starts, honouring `Retry-After`.
- No default `temperature` is sent and `thinking.type` defaults to `disabled`: the current Claude models reject
  non-default sampling values, and thinking tokens would consume the small per-step `max_tokens` budgets.
  `disabled` suits the default model `claude-haiku-5-5`. Per Anthropic's model documentation `claude-sonnet-5-5`
  needs `between_tools` instead, and `claude-opus-5-5` / `claude-fable-5-2` cannot turn thinking off, so they need
  `adaptive` or an empty `rag.llm.claude.thinking.type`. The type is global (not per prompt type), so it also
  applies to the `searchsummary` prompt type that Fess core's `POST /api/v2/search/summary` requests through
  `LlmClientManager#streamChatWithUsage(request, "searchsummary", maxTokensCap, callback)`; that path reaches
  `applyPromptTypeParams`, so `rag.llm.claude.searchsummary.max.tokens` / `.temperature` and the `4096` default apply,
  and core caps the result at `rag.summary.max.tokens`. A stream that stops early (the callback throws, or an
  `error` event arrives) cancels the HTTP request before the reader is closed, because HttpCore would otherwise
  drain the rest of the answer.
- All `rag.llm.claude.*` keys go through `getOrDefault` (`fess_config.properties`); `rag.llm.name` is a
  `conf/system.properties` key read by `getLlmType()`.
- `src/main/resources/fess_llm++.xml` wires the `claudeLlmClient` component and all injectable prompts.

## Tests

`UnitFessTestCase` + OkHttp `MockWebServer`. `ClaudeLlmClientTest` uses a `TestableClaudeLlmClient` that overrides
the config getters; `ClaudeLlmClientConfigTest` pins the real config keys and defaults;
`ClaudeLlmClientDiTest` loads `fess_llm++.xml` through `test_llm_app.xml`. A three-String `assertEquals`
binds to `(message, expected, actual)` - use the two-argument form for strings.

## Coding Conventions

- Apache License 2.0 header on all Java files (`mvn license:format`)
- Formatting by `formatter-maven-plugin` (`mvn formatter:format`)
- `final` on local variables and parameters
- Logger: Log4j2 with the `[LLM:CLAUDE]` prefix; never log request bodies at INFO or above
- Errors: wrap in `LlmException` with the error codes from `resolveErrorCode()` / `errorCodeForType()`
