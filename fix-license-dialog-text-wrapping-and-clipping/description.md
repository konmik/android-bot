# Task name
Fix license full-text dialog wrapping and bottom clipping

## Task description
In Open-source licenses, the full Apache-2.0 text dialog wraps pre-formatted lines awkwardly at narrow dialog width and clips the bottom visible line mid-text.

## Details
Observed in Settings -> Open-source licenses -> Jetpack Compose and Material 3 -> Full Apache-2.0 text. Pre-wrapped lines with leading spaces break mid-header and the bottom line in the scrollable viewport is cut in half.
