---
default: major
---

# Wait for fresh events of any type

`wait event chat TEXT`, `wait event sound ID` and `wait event TYPE` replace `wait chat` and `wait sound`. They only match events after the request or batch began, so old chat lines no longer satisfy a wait. Use `--since CURSOR` to start from a saved cursor. The `--new` flag is gone.
