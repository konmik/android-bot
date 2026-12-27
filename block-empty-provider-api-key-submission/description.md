# Task name
Block empty API key submission in provider sign-in

## Task description
Tapping Continue with an empty field on the provider sign-in screen accepts the blank input and overwrites an existing working provider key with an empty stored credential.

## Details
Observed on Settings -> Providers and models -> DeepSeek. The Continue button stays enabled when the input field is blank, and tapping it replaces `DEEPSEEK_API_KEY` with an empty `stored` entry. Disable Continue when input is blank and reject empty API keys before saving.
