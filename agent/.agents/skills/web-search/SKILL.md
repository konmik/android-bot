---
name: web-search
description: Search the web for current information and source links.
---

Resolve relative paths from this skill's directory. Use absolute paths in shell calls. Set these shortcuts to the resolved absolute paths in each shell call:

```sh
search=scripts/search.mjs
```

Run `node "$search" "query"`.
Use a query of 1-128 characters. Results contain titles, URLs, and summaries. Cite the source URLs.
The app runs SearXNG locally with the search engines and API keys selected in Settings > Web search.
If search fails, report the returned error. Search does not use AI provider credentials.
