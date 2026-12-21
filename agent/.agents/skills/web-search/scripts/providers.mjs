export const maxResults = 5;

function get(endpoint, parameters, headers) {
  const url = new URL(endpoint);
  url.search = new URLSearchParams(parameters);
  return [url, { headers: { Accept: 'application/json', ...headers } }];
}

function post(endpoint, body, headers) {
  return [new URL(endpoint), {
    method: 'POST',
    headers: { Accept: 'application/json', 'Content-Type': 'application/json', ...headers },
    body: JSON.stringify(body),
  }];
}

function withSummary(items, field, titleField = 'title') {
  if (!Array.isArray(items)) throw new TypeError('Expected a list of search results.');
  return items.filter(item => item && typeof item === 'object')
    .map(item => ({ title: item[titleField], url: item.url, summary: item[field] }));
}

export const providers = {
  braveapi: {
    requiresKey: true,
    buildRequest: (query, apiKey) => get('https://api.search.brave.com/res/v1/web/search', {
      q: query, count: maxResults, result_filter: 'web', text_decorations: 'false',
    }, { 'X-Subscription-Token': apiKey }),
    selectResults: payload => withSummary(payload.type === 'search' && payload.web == null ? [] : payload.web?.results, 'description'),
  },
  deepseek: {
    requiresKey: true,
    buildRequest: (query, apiKey) => post('https://api.deepseek.com/v1/tools/search', {
      query, count: maxResults,
    }, { Authorization: 'Bearer ' + apiKey }),
    selectResults: payload => withSummary(payload.results, 'summary'),
  },
  exaapi: {
    requiresKey: true,
    buildRequest: (query, apiKey) => post('https://api.exa.ai/search', {
      query, numResults: maxResults, contents: { text: { maxCharacters: 800 } },
    }, { 'X-API-Key': apiKey }),
    selectResults: payload => withSummary(payload.results, 'text'),
  },
  jina: {
    requiresKey: true,
    buildRequest: (query, apiKey) => post('https://s.jina.ai/search', { q: query, num: maxResults }, {
      Authorization: 'Bearer ' + apiKey, 'X-Respond-With': 'no-content',
    }),
    selectResults: payload => withSummary(payload.data, 'description'),
  },
  keenable: {
    buildRequest(query, apiKey) {
      if (apiKey) {
        return post('https://api.keenable.ai/v1/search', {
          query, max_results: maxResults, disable_cards: true,
        }, { 'X-API-Key': apiKey });
      }
      const title = process.env.APP_NAME?.trim();
      if (!title) throw new Error('APP_NAME is required.');
      return post('https://api.keenable.ai/v1/search/public', {
        query, max_results: maxResults, disable_cards: true,
      }, { 'X-Keenable-Title': title });
    },
    selectResults: payload => withSummary(payload.results, 'snippet'),
  },
  linkup: {
    requiresKey: true,
    buildRequest: (query, apiKey) => post('https://api.linkup.so/v1/search', {
      q: query, depth: 'fast', outputType: 'searchResults', maxResults,
    }, { Authorization: 'Bearer ' + apiKey }),
    selectResults: payload => withSummary(payload.results, 'content', 'name'),
  },
  mojeek: {
    requiresKey: true,
    buildRequest: (query, apiKey) => get('https://api.mojeek.com/search', { q: query, t: maxResults, fmt: 'json', api_key: apiKey }),
    selectResults: payload => withSummary(payload.response?.status === 'OK' ? payload.response.results : undefined, 'desc'),
  },
  tavily: {
    requiresKey: true,
    buildRequest: (query, apiKey) => post('https://api.tavily.com/search', {
      query, max_results: maxResults,
    }, { Authorization: 'Bearer ' + apiKey }),
    selectResults: payload => withSummary(payload.results, 'content'),
  },
};
