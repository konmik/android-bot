# Task name
Use Result instead of exceptions for failure

## Task description
Create a Result sealed class with Success and Failure variants. Add a rule to never use exceptions to return failure; use Result instead. Enforce the rule and rewrite existing code to comply.

## Details
Update failure-producing functions and their callers to return and handle Result. Add a check to enforce the rule.
