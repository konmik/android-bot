# Task name
Enforce Koin ViewModel declarations and instantiation

## Task description
ViewModels must be declared with Koin and must never be instantiated in any other way. Enforce this rule.

## Details
Update existing ViewModel declarations and instantiation sites to comply. Add a check that prevents ViewModels from being instantiated outside Koin.
