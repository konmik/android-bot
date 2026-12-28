# Task name
Restrict release ABIs and fix 16 KB alignment

## Task description
Restrict supported ABIs to 64-bit ARM and 64-bit x86, and remove or replace the 32-bit 4 KB-aligned PRoot loader binary inside 64-bit native library folders.

## Details
Third-party libraries add armeabi-v7a and x86 native binaries to the release build even though no 32-bit Linux runtime or PRoot exists. In addition, the 32-bit PRoot loader library inside arm64-v8a and x86_64 folders is 4 KB aligned instead of 16 KB aligned, which fails Google Play's 16 KB page size requirement.
