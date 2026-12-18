---
default: major
---

# Stop batches at the first failure

`batch` now stops at the first failed step by default. Add `--continue` to run the remaining steps. The `--bail` flag is gone.
