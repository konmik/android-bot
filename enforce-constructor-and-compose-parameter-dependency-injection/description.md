# Task name
Enforce constructor and Compose parameter dependency injection

## Task description
Koin dependencies must only be supplied through constructor parameters. Compose functions may use Koin injection as a default parameter value. Dependencies must never be accessed in any other way. Enforce this rule.

## Details
Update existing dependency access to comply. Add a check that rejects dependency access outside constructor parameters and Compose default parameter values.
