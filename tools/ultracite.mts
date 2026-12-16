// Re-exports the pinned Ultracite presets for the configs at the repository
// root and in web/. Bare imports resolve from the importing file, and only
// tools/ has node_modules, so those configs import from here.
export { defineConfig as defineOxfmtConfig } from "oxfmt";
export { defineConfig as defineOxlintConfig } from "oxlint";
export { default as oxfmt } from "ultracite/oxfmt";
export { default as core } from "ultracite/oxlint/core";
export { default as next } from "ultracite/oxlint/next";
export { default as react } from "ultracite/oxlint/react";
