# Task name
Split runtime assets for Play Asset Delivery

## Task description
Reduce the base module size below Google Play's 200 MB limit by moving the architecture-specific Linux runtime archives out of base assets into Play Asset Delivery packs.

## Details
The release build is about 447 MB because both arm64-v8a and x86_64 runtime archives (~190 MB each) are bundled inside the base assets folder. Move them into architecture-targeted install-time Play Asset Delivery packs so each device downloads only its own architecture and the base module stays under 200 MB.
