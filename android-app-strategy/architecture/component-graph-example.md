# Chat and search component graph example

The example screen displays chat messages, search results, and operation progress. The user can send a prompt or run a search. A service can also submit a scheduled prompt while the screen is closed.

These requirements produce two stateful components and two external gateways. `ChatViewModel` uses both components. `ChatComponentRegistry` supplies the same `ChatComponent` instance to `ChatViewModel` and `ScheduledPromptService` for the same conversation ID.

## Dependency graph

Arrows show which object uses which dependency. Shared nodes represent the same instances for the conversation.

```mermaid
flowchart TD
    ChatScreen[Chat screen in Compose] --> ChatViewModel
    ChatViewModel --> ChatComponentRegistry
    ChatViewModel --> SearchComponent
    ScheduledPromptService --> ChatComponentRegistry
    ChatComponentRegistry --> ChatComponent
    ChatComponent --> ChatGateway
    SearchComponent --> SearchGateway
    ChatGateway --> PiAPI[Pi public API]
    SearchGateway --> SearchAPI[Search API]
```

## Responsibilities

| Object | Responsibility |
| --- | --- |
| Chat screen | Render screen state and send user actions to ChatViewModel |
| ChatViewModel | Select the required components, combine their state, and coordinate screen actions |
| ScheduledPromptService | Receive a scheduled prompt request and coordinate the required component operations |
| ChatComponentRegistry | Resolve the shared ChatComponent instance for a conversation ID |
| ChatComponent | Publish immutable messages and response progress through one read-only StateFlow; process chat operation results and events |
| SearchComponent | Publish immutable search results and progress through one read-only StateFlow; process search operation results |
| ChatGateway | Encapsulate Pi chat requests and streamed events; keep its Pi session ID and transport details private |
| SearchGateway | Encapsulate search API requests and keep request details private |

## Screen state composition

`ChatViewModel` uses one pure function:

```text
toChatScreenState(chatComponentState, searchComponentState) -> ChatScreenState
```

It produces:

- Messages from `ChatComponent`.
- Search results from `SearchComponent`.
- Progress for chat and search operations.

Inside `ChatViewModel`, the two stateful component states are combined and exposed as one screen state:

```kotlin
val state: StateFlow<ChatScreenState> = combine(
    chatComponent.state,
    searchComponent.state,
    ::toChatScreenState,
).stateIn(
    scope = viewModelScope,
    started = SharingStarted.Eagerly,
    initialValue = toChatScreenState(
        chatComponent.state.value,
        searchComponent.state.value,
    ),
)
```

Here, `chatComponent` is the `ChatComponent` instance and `searchComponent` is the `SearchComponent` instance. `ChatGateway` and `SearchGateway` expose operation results and events.

The `stateIn` call creates the ViewModel's read-only `StateFlow` using its scope and the same pure function for the initial value. The published screen state never feeds back into this combination.

## Sending from the screen

`ChatViewModel` resolves its `ChatComponent` through the shared `ChatComponentRegistry` using the conversation ID.

`ChatViewModel` receives the prompt and invokes `ChatComponent`'s send operation.

`ChatComponent` calls `ChatGateway`. `ChatGateway` performs the Pi operation and delivers results or events. `ChatComponent` updates its published state, and `ChatViewModel`'s combination produces the new screen state for Compose.

For a search action, `ChatViewModel` invokes `SearchComponent` with the query. `SearchComponent` calls `SearchGateway` and publishes the resulting state. The same combination updates the screen.

Gateway operations use coroutines and return Result when failures are expected. IO and operation calls happen outside the pure state composition function.

## Sending from a service

`ScheduledPromptService` receives a scheduled prompt request and resolves `ChatComponent` through the same `ChatComponentRegistry` and conversation ID. It calls that component's send operation.

`ChatComponent` publishes progress through the same state used by the screen. When the screen is open, `ChatViewModel` observes that state and Compose renders it.

The components and gateways are independent of which root invokes them.
