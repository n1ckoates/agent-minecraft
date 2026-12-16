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
    {
      // Release steps run one at a time on purpose: native builds, npm
      // packs, ordered publishes, retries and polling. Their tests drive
      // the same sequences.
      files: ["scripts/**"],
      rules: { "no-await-in-loop": "off" },
    },
    {
      // Fakes stand in for async clients, so they reject rather than throw
      // even when they have nothing to await.
      files: ["scripts/**/*.test.mjs"],
      rules: { "require-await": "off" },
    },
  ],
});
