Claude LLM Plugin for Fess
==========================

## Overview

This plugin provides Anthropic Claude integration for Fess's RAG (Retrieval-Augmented Generation) features. It lets Fess use Claude models through the Anthropic Messages API for intent detection, answer generation, document summarization, FAQ handling and the AI search summary. Both synchronous (`chat`) and streaming (`streamChat`) calls are supported. Embeddings are not part of this plugin.

## Requirements

- Fess 15.11 or later (build and install the plugin against the same Fess minor version)
- Java 21 or later
- An Anthropic API key

## Installation

1. Build or download the plugin JAR (`fess-llm-claude-<version>.jar`)
2. Place it in your Fess plugin directory
3. Restart Fess

For detailed instructions, see the [Plugin Administration Guide](https://fess.codelibs.org/14.19/admin/plugin-guide.html).

## Configuration

This plugin reads two kinds of properties from two independent Fess configuration channels. A value placed in the wrong file is silently ignored.

- **`rag.llm.claude.*` / `rag.chat.*`** (the tables below): `fess_config.properties` (or a `-Dfess.config.<key>` JVM argument), loaded once at boot. A change requires a restart.
- **`rag.llm.name`**: `conf/system.properties` (or `-Dfess.system.rag.llm.name=claude`). It is not read from `fess_config.properties`.

### Enabling the Plugin

| Property | Default | Description |
|----------|---------|-------------|
| `rag.llm.name` | - | Set to `claude` to activate this plugin as Fess's RAG LLM backend (`conf/system.properties`). |

### RAG Chat / LLM

| Property | Default | Description |
|----------|---------|-------------|
| `rag.chat.enabled` | `false` | Enable the RAG chat feature |
| `rag.llm.claude.api.key` | - | Anthropic API key (required). Sent as the `x-api-key` header. |
| `rag.llm.claude.api.url` | `https://api.anthropic.com` | API base URL. `/v1/messages` is appended. |
| `rag.llm.claude.model` | `claude-haiku-5-5` | Model id, e.g. `claude-haiku-5-5`, `claude-sonnet-5-5`, `claude-opus-5-5` |
| `rag.llm.claude.timeout` | `120000` | HTTP request timeout in milliseconds |
| `rag.llm.claude.anthropic.version` | `2023-06-01` | Value of the `anthropic-version` request header |
| `rag.llm.claude.max.tokens` | `4096` | `max_tokens` used when a request carries none (the Messages API requires it) |
| `rag.llm.claude.thinking.type` | `disabled` | `thinking.type` sent with every request: `disabled`, `adaptive`, `between_tools`, or empty to send no `thinking` field. See [Thinking](#thinking). |
| `rag.llm.claude.retry.max` | `3` | Maximum HTTP attempts per call (the initial attempt plus retries) on `429`, `500`, `502`, `503`, `504` and `529` |
| `rag.llm.claude.retry.base.delay.ms` | `2000` | Base delay (ms) of the exponential backoff. A `Retry-After` header (seconds, capped at 60) takes precedence. |
| `rag.llm.claude.availability.check.interval` | `60` | Interval (seconds) of the availability check (`GET /v1/models`) |
| `rag.llm.claude.<promptType>.max.tokens` | built-in per prompt type | Overrides the `max_tokens` default of one prompt type |
| `rag.llm.claude.<promptType>.temperature` | not sent | Sent as `temperature` when set. See [Sampling parameters](#sampling-parameters). |
| `rag.llm.claude.answer.context.max.chars` | `16000` | Maximum characters of retrieved context passed to the `answer` prompt |
| `rag.llm.claude.summary.context.max.chars` | `16000` | Maximum characters of the document passed to the `summary` prompt |
| `rag.llm.claude.faq.context.max.chars` | `10000` | Maximum characters of retrieved context passed to the `faq` prompt |
| `rag.llm.claude.chat.evaluation.max.relevant.docs` | `3` | Maximum number of relevant documents for evaluation |
| `rag.llm.claude.chat.evaluation.description.max.chars` | `500` | Maximum characters of each document description during evaluation |
| `rag.llm.claude.history.max.chars` | `10000` | Maximum characters of conversation history |
| `rag.llm.claude.history.assistant.max.chars` | `1000` | Maximum characters kept from each assistant turn |
| `rag.llm.claude.history.assistant.summary.max.chars` | `1000` | Maximum characters kept from each assistant summary |
| `rag.llm.claude.intent.history.max.messages` | `10` | Maximum history messages passed to the intent prompt |
| `rag.llm.claude.intent.history.max.chars` | `5000` | Maximum history characters passed to the intent prompt |
| `rag.llm.claude.max.concurrent.requests` | `5` | Maximum concurrent in-flight requests (read by the base `AbstractLlmClient`) |
| `rag.llm.claude.concurrency.wait.timeout` | `30000` | Milliseconds a request waits for a concurrency slot (read by the base `AbstractLlmClient`) |

`<promptType>` is one of `intent`, `evaluation`, `unclear`, `noresults`, `docnotfound`, `direct`, `faq`, `answer`, `summary`, `queryregeneration`. Built-in `max_tokens` defaults: `evaluation` and `queryregeneration` 256; `intent`, `unclear`, `noresults` and `docnotfound` 512; `direct` and `faq` 2048; `summary` 4096; `answer` 8192.

### Thinking

Recent Claude models think by default, and thinking tokens count against `max_tokens`. The RAG steps use small `max_tokens` budgets, so this plugin sends `thinking: {"type": "disabled"}` by default, which the default model `claude-haiku-5-5` accepts. Some models reject `disabled` (for example `claude-sonnet-5-5` answers HTTP 400): set `rag.llm.claude.thinking.type=between_tools` for them, or empty to send no `thinking` field. With `adaptive`, raise the `<promptType>.max.tokens` values so the answer is not cut off; thinking content is never forwarded to the user.

### Sampling parameters

No `temperature` is sent unless `rag.llm.claude.<promptType>.temperature` is set, because the current Claude models reject non-default sampling parameters with HTTP 400.

### Error mapping

| Condition | `LlmException` error code |
|-----------|---------------------------|
| HTTP 401, 403 / `authentication_error`, `permission_error` | `auth_error` |
| HTTP 429 / `rate_limit_error` | `rate_limit` |
| HTTP 500, 502, 503, 504, 529 / `overloaded_error`, `api_error` | `service_unavailable` |
| HTTP 404 / `not_found_error` | `model_not_found` |
| HTTP 408, socket or connect timeout | `timeout` |
| Unparseable response, stream that ends before `message_stop` | `invalid_response` |
| Connection failure | `connection_error` |
| Anything else (for example HTTP 400) | `unknown` |

Retryable statuses are retried before the response body starts; an error that occurs while a stream is flowing is not retried.

## Usage reporting

Input and output tokens (`input_tokens` plus any cache read / creation tokens, and `output_tokens`) are reported for both `chat` and `streamChat`, so the Fess chat usage log counts them.

## Building

```bash
mvn formatter:format && mvn license:format
mvn test
mvn package
```

Requires `fess-parent` and Fess `15.11.0-SNAPSHOT` (or the matching release) in the local Maven repository.

## License

Apache License 2.0
