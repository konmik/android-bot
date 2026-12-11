# Task name
Refactor AndroidComponentFactory in androidApp

## Task description
Refactor AndroidComponentFactory in androidApp so it does not instantiate components directly. Follow the approach used in rewrite.

## Details
Use the rewrite factory's PiProcessService resolution through Koin as the reference. Register the androidApp components with Koin and resolve them from the factory instead of calling their constructors there. Preserve the framework delegation for other component classes.
