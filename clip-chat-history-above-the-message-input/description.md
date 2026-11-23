# Task name
Clip chat history above the message input

## Task description
Keep chat history above the message input. When a reply is fully received, scroll the conversation upward once if needed to bring the reply into view. Keep the scroll position fixed as partial reply text streams in.

## Details
With the keyboard open, submit a prompt for a numbered list of twenty fruit names. Wait for the reply, then dismiss the keyboard without scrolling. On Android 17, part of a list row is visible below the composer, near the gesture bar.

Verify that partial reply updates leave the reading position fixed. When the reply completes, show the full reply above the composer if it fits. For longer replies, bring the end into view. Verify that chat history remains clipped above the composer with the keyboard both visible and dismissed.

The Chat window requirements currently say to keep the reading position fixed when a reply finishes. Update that wording to match the scroll on completion.
