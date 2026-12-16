import { core, defineOxlintConfig } from "./tools/ultracite.mts";

// Oxlint doesn't carry env or ignorePatterns over through extends.
export default defineOxlintConfig({
  env: core.env,
  extends: [core],
  ignorePatterns: core.ignorePatterns,
  overrides: [
    {
      env: { browser: false, node: true },
      files: ["bin/**", "scripts/**", "tools/**", "*.config.mts"],
    },
  ],
});
