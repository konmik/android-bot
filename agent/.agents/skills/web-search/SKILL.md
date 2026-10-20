---
name: web-search
description: Search the web for current information and source links.
---

Resolve relative paths from this skill's directory. Use absolute paths in shell calls. Set these shortcuts to the resolved absolute paths in each shell call:

```sh
search=scripts/search.sh
```

Run `$search "query"`.
Use a query of 1-128 characters. Results contain titles, URLs, and summaries. Cite the source URLs.
