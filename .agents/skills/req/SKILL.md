---
name: req
description: Add an app requirement, implement it, and document how it works.
---

- Add or update the requirement as a `###` heading in `spec/<feature>.md`.
- List each requirement as requested by the user as a list item.
- Split complex requirements into simpler requirements.
- For a new feature, create a file named with lowercase words separated by hyphens and a `##` feature heading.
- Implement.
- Add a few short sentences below the requirements explaining the implementation.
- Update other affected requirements and explanations to match the changed behavior.

Example:

User: "feature login screen, user enters email and password, login button. add validation too"

```markdown
## Login screen

### Login form

- User can enter email
- User can enter password
- Email is validated before login
- User can press login button to log in

The form is implemented with a screen in Compose, using MVVM architecture.
ViewModel calls login endpoint of AuthAPI interface implemented with Retrofit.
Validation is inside the screen, error is shown as a hint under the email field.
The error is reset when the user modifies email.
On login failure the error is shown as a dialog.
On successful login the login screen is closed and navigates to the main screen, the authentication token is saved.
```

Make the explanation concise, after generation make a second pass and remove all unrelated information, duplicate information, obvious information or information that will not be useful for the next agent to understand why it was implemented this way. Remove all historical references, the feature must only explain how the feature works right now, not how it was working or what changes were made. 
