## Model configuration

### Pi selects models from authenticated providers.

- Support the providers and models available through Pi.
- Use Pi's default for new conversations and its saved model for an existing conversation.
- Keep model selection and persistence in Pi.

The shared model runtime applies the image-input restriction described in [Settings](settings.md) before Pi resolves a model.

### The app bundles MODEL_API_DEV_KEY from the local .env file.

- Supply the local development key to Pi as DEEPSEEK_API_KEY.
- Keep the development key outside version control.

Configuration generation copies the key into a bundled JSON asset. It rejects tracked local configuration or generated output. Both debug and release builds use this configuration.

### Saved DeepSeek credentials take precedence.

- Use saved Pi credentials before the bundled development key.
- Read changed credentials without requiring a conversation restart.

Pi uses its private auth file.
