# Task name
Show pairing permission errors by Start pairing

## Task description
Make the notification permission blocker visible when the user tries to pair Android debugging.

## Details
On Android 17, deny notifications during Grant Permissions. Open Android debugging from the home setup card and tap Start pairing. The button appears to do nothing. Scrolling past all four pairing steps reveals "Allow notifications to enter the pairing code while Settings is open."

Show the blocker in the current viewport when pairing fails and give the user a direct way to enable notifications. Leave the pairing notification flow intact.
