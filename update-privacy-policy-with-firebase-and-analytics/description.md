# Task name
Update privacy policy with Firebase and analytics

## Task description
Update the privacy policy to include Firebase and analytics.

## Details
- Update `androidApp/src/main/assets/data_policy.json` (rendered by `DataPolicySource` and `DataPolicyScreen`).
- Revise `shortVersion` to remove the "collect no analytics" and "never receive your data" claims and accurately summarize Firebase Analytics and Crashlytics collection.
- Add entries under `leaves` ("What leaves your phone") documenting data sent to Google Firebase (Firebase Analytics usage events and Firebase Crashlytics crash/diagnostic reports), clarifying what is collected and that chat prompts, files, and credentials are not included.
- Update `deletion` ("Retention and deletion") to replace the "Zero developer storage" claim with accurate Firebase retention and deletion details, and update `security` if applicable.
- Update `effectiveDate` and the effective date text in the `contact` section.
- Update related tests (`DataPolicySourceTest`, `DataPolicyViewModelTest`, `DataPolicyScreenTest`) if they assert on policy contents.
