## Web search

### The agent calls the selected search provider directly.

- Call documented general web search APIs over HTTPS.
- Accept a nonblank query of 1 to 128 Unicode characters.
- Return up to five results with a title, URL, and plain-text summary of up to 800 characters each.
- Use search engine credentials independently of the selected AI model.

The app supplies the web search skill to each Pi Durable session. Its Node CLI calls the provider and maps the response to the same result format for each provider.

| API key | Providers |
| --- | --- |
| Required | Brave Search, DeepSeek, Exa, Jina AI, Linkup, Mojeek, Tavily |
| Optional | Keenable |

### Users select a default search engine and supply API keys.

- List supported providers from the bundled provider catalogue.
- Require a supported default engine to run a search. Require its API key when the provider needs one.
- Apply saved settings to the next search request.
- Store engine choices and keys in private app storage excluded from Android backup and device transfer.

The engine picker reads the bundled provider list when it opens. Preferences store selected engines by their stable IDs along with their keys. Search and saved settings resolve those IDs individually.

### The app provides search settings on request.

- Validate the conversation owner before returning the default engine and its API key.
- Use the socket only to fetch engine settings for web search.
- Send a key only to its provider's HTTPS API, using the provider's authentication format. Keep keys out of CLI arguments, environment variables, search results, and errors.
- Keep request parameters and credentials in memory during the provider call. Cancel the request when the search stops.

The Node CLI requests the current default engine and key through the existing app socket for each search.
