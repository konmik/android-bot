# Web search

Ask the bot to research a topic using its bundled web-search skill and return a source URL in chat.

## Sub-features

- Discover and invoke the bundled `web-search` skill (`scripts/search.mjs`) from a chat request.
- Show a collapsed `Run command` or `Run commands` tool row and a sourced answer.
- Open the source through Android's registered browser.

## How to get to it (user POV)

Configure a default engine under Settings -> Web search (Keenable works without an API key; Brave Search, DeepSeek, Exa API, Jina AI, Linkup, Mojeek, and Tavily require an API key). Open chat, ask the bot to search the web, send the request, and read or open a cited source.

## Driving it with ADB

Preconditions: launch and doctor pass, an empty composer, a configured AI model, a configured default web search engine in Settings -> Web search (with a valid search API key unless using Keenable), network access, and a browser for opening sources.

- **Search through chat.** Run `python $verify drive --run $run --feature search`. It asks the bundled web-search skill for DeepSeek Search API documentation, a unique token, and a uniquely labeled Source link in its own paragraph.
- **Prove actual search.** Require a `Run command` or `Run commands` tool row and sourced answer. In the retained `search-<id>/session-proof.json`, require the current request's Bash call containing `search.mjs` and its linked successful tool result. The helper copies the matching durable SQLite conversation from `files/linux/data/sessions`, including its WAL, checks integrity, and retains `conversation.sqlite`. A model-generated URL without a successful search result fails the journey.
- **Open source.** The same driver taps the unique Source link in the rendered answer, captures the external Android activity, and returns to chat. Retain the prompt, action journal, result, database proof, and screenshots.

## Gotchas

- A URL assertion is only a response check; session evidence must prove the real search helper ran successfully.
- Search makes real network calls and writes chat history. There is no dry-run.
- A provider/search error is a failed journey, not permission to substitute canned results.
