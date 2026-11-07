# Stateful component rules

Use a consistent state contract and dependency composition approach throughout the Kotlin app.

## Stateful components

- A stateful component is a kind of gateway that exposes immutable application state through one read-only `StateFlow`.
- Each component has one responsibility.
- Each piece of state has one authoritative owner. Other components observe or derive from that state.
- Published state is an immutable data class or a sealed hierarchy of immutable states.
- Keep mutable implementation state and runtime resources private. Published state contains data.
- Expose actions and command results through methods.
- Share components when ViewModels or services need the same state or behavior.

## State updates and dependency composition

- Update the component's own state from operation results and external events.
- When deriving state from dependency states, use `combine` and one pure function.
- For dependency-derived state, use the same function for the initial state and subsequent dependency updates.
- The component's published state is the destination. Never feed it back into its own `combine`.
- Keep dependencies flowing in one direction, without cycles.
- Keep IO and commands outside the composition function. Dependency observation, state calculation, and actions have distinct roles.
- Calculate ongoing dependency state from observed emissions. Reading current values for initialization or command decisions does not replace observation.

## ViewModels and Compose

- Lifecycle rules apply to ViewModels through existing Android lifecycle owners and coroutine scopes.
- Screens receive application state through their owning ViewModel and send actions through its methods.
- Compose owns layout, scrolling, focus, animations, and short lived presentation state.


## Example

```Kotlin
class Chat(
    // dependencies: gateways, services, other stateful components
    val session: SessionGateway,
    val user: UserProfile,
    val connection: InternetMonitor,
) {
    // Initial state is derived from the current state of dependencies
    val mutableState = MutableStateFlow<ChatState>(initialState(session.state.value, connection.state.value))
    val state = mutableState.asSharedState()
    
    // ChatState is an immutable data structure, no references to mutable objects, no functions, no handles. Only update can be used to modify state.
    // No side-effects allowed, no wrapping into synchronized or other patterns is necessary. 
    val update: Update<ChatState> = { transform -> state.update { it.transform() } }
    
    init {
        // state of dependencies is combined directly into the state of the component
        scope.launch {
            combine(user.state, connection.state) { userState, connectionState -> userState to connectionState }
                .collect { (userState, connectionState) ->
                    update { copy(user = userState.takeIf { connectionState == true }) }
                }
        }

        scope.launch {
            state.collect { now ->
                // this is where effects derived from state are called, typically in form of apply/reconcile
            }
        }
    }

    // commands issues by users of the stateful object
    suspend fun openChat() {
        // do operations first
        session.prepareCache()

        // update state atomically at the end
        update { copy(isOpened = true) }
    }
}

// Model lifecycle with sealed interfaces
sealed interface ChatState {
    data object Loading: ChatState
    data class State(val user: User, val isConnected: Boolean, isOpened: Boolean = false): ChatState
}
```

### Do not
- Model actions inside state. Avoid using Redux-like data classes to represent actions. Reducers are forbidden.
    Instead, model actions as functions, there is no need to add intermediate representations when a simpler method works.
- Add other variables on top of `mutableState`. If you cannot avoid adding more variables, it means that the component is responsible for too many things, and it makes sense to split it.
