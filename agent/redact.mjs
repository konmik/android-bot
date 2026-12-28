export function redact(event, secrets = []) {
  const values = [process.env.DEEPSEEK_API_KEY, ...secrets].filter(Boolean);
  const textFields = new Set(["text", "content", "error", "message", "delta", "errorMessage", "instructions", "refreshError", "selectionError", "activityMessage"]);
  const pattern = new RegExp(values.sort((a, b) => b.length - a.length).map(secret => secret.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")).join("|") || "(?!)", "g");
  return JSON.stringify(event, (key, value) => textFields.has(key) && typeof value === "string" ? value.replace(pattern, "[redacted]") : value);
}

export async function createEventRedactor(runtime, readCredential) {
  const secrets = new Set();
  const providers = new Set();
  const collect = value => {
    if (typeof value === "string" && value.length) secrets.add(value);
    else if (value && typeof value === "object") Object.values(value).forEach(collect);
  };
  const capture = () => {
    try {
      for (const providerId of providers) {
        const value = readCredential(providerId);
        for (const [key, item] of Object.entries(value ?? {})) {
          if (/^(key|access|refresh)$|token|secret|password|authorization|apiKey/i.test(key)) collect(item);
        }
        for (const [key, item] of Object.entries(value?.env ?? {})) {
          if (/key|token|secret|password|authorization|credential/i.test(key)) collect(item);
        }
      }
      for (const [key, item] of Object.entries(process.env)) {
        if (/key|token|secret|password|authorization|credential/i.test(key)) collect(item);
      }
    } catch {
      throw new Error("Could not load credential redaction.");
    }
  };
  const refresh = async () => {
    try {
      for (const { providerId } of await runtime.listCredentials()) providers.add(providerId);
    } catch {
      throw new Error("Could not load credential redaction.");
    }
    capture();
  };
  await refresh();
  return { refresh, serialize: (event, transient = []) => {
    capture();
    return redact(event, [...secrets, ...transient]);
  } };
}

function rememberAuthResponse(secrets, value) {
  if (!value) return;
  secrets.add(value);
  secrets.add(encodeURIComponent(value));
  try {
    const url = new URL(value);
    for (const [key, item] of [...url.searchParams, ...new URLSearchParams(url.hash.slice(1))]) if (/code|token|state|secret|key/i.test(key) && item) {
      secrets.add(item);
      secrets.add(encodeURIComponent(item));
    }
  } catch {}
}

export class AuthenticationAttempt {
  controller = new AbortController();
  #prompt;
  #secrets = new Set();
  #complete;
  #serialize;
  finished = new Promise(resolve => { this.#complete = resolve; });

  constructor(serialize = redact) {
    this.#serialize = serialize;
  }

  request(request, id, send) {
    request.signal?.throwIfAborted();
    this.controller.signal.throwIfAborted();
    let abort;
    const result = new Promise((resolve, reject) => {
      this.#prompt = { id, type: request.type, resolve };
      abort = () => {
        if (this.#prompt?.id === id) {
          this.#prompt = undefined;
          send({ type: "auth_prompt_closed", promptId: id });
        }
        reject(new Error("Authentication cancelled."));
      };
      request.signal?.addEventListener("abort", abort, { once: true });
      this.controller.signal.addEventListener("abort", abort, { once: true });
      const { signal, ...fields } = request;
      send({ type: "auth_prompt", prompt: { ...fields, id } });
    });
    return result.finally(() => {
      request.signal?.removeEventListener("abort", abort);
      this.controller.signal.removeEventListener("abort", abort);
      if (this.#prompt?.id === id) this.#prompt = undefined;
    });
  }

  respond(id, value) {
    if (this.#prompt?.id !== id) return;
    const prompt = this.#prompt;
    if (prompt.type === "secret" || prompt.type === "manual_code") rememberAuthResponse(this.#secrets, value);
    this.#prompt = undefined;
    prompt.resolve(value);
  }

  redact = event => this.#serialize(event, this.#secrets);

  finish() {
    this.controller.abort();
    this.#prompt = undefined;
    this.#secrets.clear();
    this.#complete();
  }
}
