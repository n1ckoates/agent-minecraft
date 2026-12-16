# Releases

The [CI workflow](../.github/workflows/ci.yml) builds native executables for macOS arm64, macOS x64 and Linux x64. One version covers the CLI, renderer, Fabric mod and skill. npm users install `agent-minecraft`. npm chooses one optional binary package. GitHub Releases offers the same executables with `SHA256SUMS`.

## Describing changes

For each user-visible change, run `knope document-change` or add a uniquely named Markdown file to `.changeset/`. A feature might use this format.

```md
---
default: minor
---

# Inspect saved paintings

Describe what changed and how to use it.
```

| Change | Type |
| --- | --- |
| New Minecraft version, even a patch, or incompatible CLI or JSON change | major |
| Feature | minor |
| Fix | patch |

Knope 0.23.2 applies a major change at 0.2.0 as 0.3.0. A feature or fix at 0.2.0 becomes 0.2.1. At 1.0 and above the bump matches the change type. The tool targets exactly one stable game version. `./gradlew updateMinecraft` generates the major file when the game version changes. Review and commit it alongside `package.json`. Keep only change files under `.changeset/`. Internal refactors, documentation and CI changes need no entry.

Commit messages are ignored. Leave the version, changelog, release PR and tags to the workflow.

## Publishing setup

GitHub Actions may create pull requests. The bot needs write access to the `release` branch, releases and new `v*` tags. The GitHub environment `npm` is limited to main. Releases must stay editable because the workflow removes temporary draft assets after publishing.

Each npm package uses GitHub Actions as its [trusted publisher](https://docs.npmjs.com/trusted-publishers/) with owner `n1ckoates`, repository `agent-minecraft`, workflow filename `ci.yml` and environment `npm`. GitHub-hosted runners obtain a short-lived OIDC credential, so no npm token is needed, and npm adds provenance automatically.

- `agent-minecraft`
- `@agent-minecraft/darwin-arm64`
- `@agent-minecraft/darwin-x64`
- `@agent-minecraft/linux-x64`

CI publishes only while the repository variable `RELEASE_ENABLED` is `true`. Set it to anything else to pause releases without affecting checks.

## What CI does

CI checks PRs and main pushes with Gradle, Go and Node. Live Minecraft and GPU tests stay manual. GitHub [queues main runs](https://docs.github.com/en/actions/how-tos/write-workflows/choose-when-workflows-run/control-workflow-concurrency) while a release is in progress.

- **Published version.** When both the tag and completed GitHub release exist, Knope refreshes the release PR from pending changes. Merging it naturally starts the next release.
- **New version.** CI checks the build and staged tarballs, creates the tag and stores executables, checksums and tarballs on a draft release. A retry resumes the original tagged commit and reuses the staged bytes.
- **Publication.** The runner records each attempt in a draft asset before submitting a package. It waits for npm to serve the exact SHA-512 integrity of every native package before submitting the launcher. It then waits for the launcher, rechecks all four, publishes the GitHub release and removes temporary staging assets.

## Manual recovery

- A missing npm version may still be in scanning. The workflow retries reads and polls for up to 45 minutes per stage. **Re-run failed jobs** to resume. A recorded attempt only checks visibility, even after a lost response. A matching npm integrity counts as success.
- If the registry definitively rejected a publish, fix the cause, then remove only that package's `npm-<artifact-name>.publish.json` marker from the draft before retrying. For example, `@agent-minecraft/linux-x64` uses `npm-agent-minecraft-linux-x64.publish.json`. Confirm rejection with npm and check the original job log first. A 404 alone cannot establish rejection. Keep the original tarballs and tag.
- An integrity conflict stops the run. Never replace a published version or move a tag. Investigate the uploaded assets and the registry copy before releasing a corrected version. A partial draft can be rebuilt automatically until a publish attempt is recorded. After that, restore any missing artifacts from the original build.
- A later main run retries cleanup of leftover staging assets. Keep the draft and tag while a release is in flight.

## Local checks

```sh
./gradlew test installDist
(cd cli && go vet ./... && go vet -tags embedded ./... && go test -tags embedded ./internal/bundle)
node --test scripts/*.test.mjs
node scripts/package.mjs
knope --validate
knope --dry-run prepare-release
```

`installDist` writes the embedded pins and JARs to `cli/internal/bundle/`. Packaging cross-compiles `cli/` with those files and fails if they are missing or stale. The dry run needs a pending change file to propose a version. Staging writes to `build/release/bin/` and `build/release/npm/`. Local tests simulate GitHub and npm without publishing. The source manifest is private to prevent a direct publish of the checkout.
