# Task name
Configure release signing and App Bundle build

## Task description
Set up release signing with the existing keystore and produce a signed Android App Bundle with code shrinking and resource shrinking enabled.

## Details
Release builds currently produce an unsigned APK with minification disabled while Crashlytics mapping upload is enabled. Configure release signing using the keys in C:/g/_p/MyPrivateBot/, enable R8 minification and resource shrinking, and verify the signed release App Bundle builds cleanly.
