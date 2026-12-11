## Image attachments

### Attach images from the message input

- Show a + button below the message input on the left.
- The + button opens a popup menu.
- The menu allows the user to pick an image.
- The menu allows the user to take a photo.
- Send attached images to the model with the chat message.
- Show a preview of each sent image in chat.

### Prepare and retain image files

- Downscale opaque, still images to a maximum longest edge of 1536 pixels while preserving aspect ratio.
- Never upscale images.
- Encode opaque, still images as JPEG at quality 90, including opaque PNGs.
- Skip optimization for images with transparency or animation.
- Keep a local copy of the original for images with transparency or animation.
- Store each final image in persistent app-private storage and link it to its chat message.
- Use the same final file when sending the image to the AI and displaying it in chat.
- Keep the final image for as long as its message exists.
- Reuse decoded previews already in memory.
- Do not create separate thumbnail files.
- Delete only intermediate processing files after completion or failure.
- Never delete the final image during cleanup.

Session attachment files live alongside persistent conversation data, so chat history and backups retain them.
The runtime reads those files to create image content for the model and returns file references to the chat.
The preview cache holds decoded images in memory without writing thumbnails.
Saved UI state retains draft attachments. Failed submissions restore the draft before worker acceptance.
