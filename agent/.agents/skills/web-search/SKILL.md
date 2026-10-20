---
name: web-search
description: Search the web for current information and source links.
---

Paths are relative to the agent folder, three levels above this skill directory. Resolve them from that folder when setting variables in each shell call:

```sh
search=.agents/skills/web-search/scripts/search.sh
```

Run `$search "query"`.
Use a query of 1–128 characters. Results contain titles, URLs, and summaries. Cite the source URLs.
