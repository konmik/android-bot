## Chat opening

- A chat has one fixed working directory for its lifetime.
- General chat uses `/workspace`.
- Project chat uses the selected project directory.

*Spec*

- ChatViewModel owns the immutable opening parameter and opens the conversation.
- Chat opening does not use a separate route view model.
