# Task name
Forbid overrides in rewrite data classes

## Task description
Write a lint check that forbids `override` declarations in Kotlin data classes in the rewrite module. Refactor all findings.

## Details
Use the rewrite module's existing lint setup. Cover overriding properties declared in the primary constructor as well as overriding members declared in the class body. Preserve existing behavior when refactoring the findings.
