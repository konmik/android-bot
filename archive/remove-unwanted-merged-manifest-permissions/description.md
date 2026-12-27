# Task name
Remove unwanted merged manifest permissions

## Task description
Strip Advertising ID, Ad Services, Read Phone State, and legacy external storage permissions merged by third-party dependencies from the release manifest.

## Details
Firebase Analytics merges Advertising ID and Ad Services permissions even though advertising ID collection is disabled in app settings and in the privacy policy. The ADB library targets an old SDK level and causes Android to inject Read Phone State, Read External Storage, and Write External Storage. Remove all of these from the merged release manifest.
