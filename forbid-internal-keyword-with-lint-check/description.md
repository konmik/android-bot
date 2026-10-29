# Task name
Forbid internal keyword with lint check

## Task description
The internal keyword is forbidden. This is a single module app, so internal does not protect anything and adds clutter. Enforce this rule with a lint check.

## Details
Remove existing internal modifiers and add a lint check that rejects their use.
