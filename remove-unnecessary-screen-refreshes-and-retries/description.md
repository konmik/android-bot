# Task name
Remove unnecessary screen refreshes and retries

## Task description
Review all screens and remove data refreshes triggered by resume or other activity lifecycle events. Remove retries and other excessive failure handling for local requests.

## Details
Use Add Provider as an example. Load local data when the ViewModel is created and reload when a relevant input changes, such as a filter.
