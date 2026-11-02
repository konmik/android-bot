# Service rules

Services and ViewModels are roots of the same component graph.

- A ViewModel serves a screen.
- A service serves external events or requests.
- Each selects and coordinates the components and gateways needed for its purpose.

Reusable components and gateways stay independent of which root invokes them.
