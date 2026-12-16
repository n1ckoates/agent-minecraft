import root from "../oxlint.config.mts";
import { defineOxlintConfig, next, react } from "../tools/ultracite.mts";

// Oxlint lints each file with its nearest config alone, so this extends the
// root config and repeats the properties that extends doesn't carry over.
export default defineOxlintConfig({
  env: root.env,
  extends: [root, react, next],
  ignorePatterns: root.ignorePatterns,
});
