#!/usr/bin/env node
// Release automation for agent-minecraft, run by .github/workflows/ci.yml.
// See docs/releases.md for the flow, publishing setup and manual recovery.
//
//   state                  Decide whether main's version is released. Writes
//                          version, tag, sha, minecraft and state=released|release
//                          to $GITHUB_OUTPUT.
//   check-changeset BASE   Fail unless a change to minecraft.version since BASE
//                          comes with a major change file in .changeset/.
//   stage DIR SHA          Verify build/release in DIR, create the tag at SHA and
//                          upload the artifacts to a draft GitHub release.
//   publish                Publish the staged npm packages: platform packages,
//                          then the root package once each is visible on npm.
//   finalize               Publish the draft GitHub release once npm has the root.
//   cleanup                Remove staging assets from the published release.
//
// The tag and the draft release are the durable record. Every command can be
// rerun: it resumes from what GitHub and npm already hold. Uses only the Node
// standard library, the npm CLI and tar.

// oxlint-disable max-classes-per-file -- each client defines its own error type

import { execFile } from "node:child_process";
import { createHash } from "node:crypto";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { setTimeout as sleepFor } from "node:timers/promises";
import { promisify } from "node:util";

import { platformName, TARGETS, targetKey } from "./package.mjs";

// Draft assets that exist only to resume a release. Removed once it's public.
export const STAGING_PREFIX = "npm-";

// ---------------------------------------------------------------------------
// Release layout

export const releaseLayout = (root, version) => {
  const natives = TARGETS.map((target) => ({
    name: platformName(target),
    version,
    file: `${root}-${targetKey(target)}.tgz`,
    native: true,
  }));
  const packages = [
    ...natives,
    { name: root, version, file: `${root}.tgz`, native: false },
  ].map((p) => ({
    ...p,
    asset: `${STAGING_PREFIX}${p.file}`,
    marker: `${STAGING_PREFIX}${p.file.replace(/\.tgz$/u, "")}.publish.json`,
  }));
  const binaries = TARGETS.map((target) => `${root}-${targetKey(target)}`);
  return {
    packages,
    binaries,
    assets: [...binaries, "SHA256SUMS", ...packages.map((p) => p.asset)],
  };
};

export const tagFor = (version) => `v${version}`;
export const releaseName = (root, version, minecraft) =>
  `${root} ${version} for Minecraft ${minecraft}`;

export const integrityOf = (buffer) =>
  `sha512-${createHash("sha512").update(buffer).digest("base64")}`;

export const sha256Of = (buffer) =>
  createHash("sha256").update(buffer).digest("hex");

export const parseSums = (text) => {
  const sums = new Map();
  for (const line of text.split("\n")) {
    if (!line.trim()) {
      continue;
    }
    const match = /^(?<sha>[0-9a-f]{64}) [ *](?<file>.+)$/u.exec(line);
    if (!match) {
      throw new Error(`SHA256SUMS has an unreadable line: ${line}`);
    }
    sums.set(match.groups.file, match.groups.sha);
  }
  return sums;
};

// The section of CHANGELOG.md for one version, without its heading.
export const changelogSection = (changelog, version) => {
  const lines = changelog.split("\n");
  const heading = new RegExp(
    `^## ${version.replaceAll(".", "\\.")}(?:\\s|$)`,
    "u"
  );
  const start = lines.findIndex((line) => heading.test(line));
  if (start === -1) {
    return null;
  }
  let end = lines.findIndex((line, i) => i > start && line.startsWith("## "));
  if (end < 0) {
    end = lines.length;
  }
  return lines
    .slice(start + 1, end)
    .join("\n")
    .trim();
};

export const releaseBody = ({ root, version, minecraft, java, notes }) => {
  const body = [
    `Requires Minecraft Java Edition ${minecraft} and Java ${java}.`,
    "",
    "```sh",
    `npm install --global ${root}@${version}`,
    "```",
    "",
    "The standalone executables below match the npm platform packages. Check them against `SHA256SUMS`.",
    "",
    notes || "",
  ]
    .join("\n")
    .trim();
  return `${body}\n`;
};

// The version of Minecraft a package.json targets. Accepts a parsed object.
export const minecraftOf = (manifest) => {
  const value = manifest?.minecraft?.version;
  return value === undefined ? undefined : String(value);
};

// ---------------------------------------------------------------------------
// Change files

// Front matter values of a change file, e.g. { default: 'major' }.
export const changeTypes = (text) => {
  const match = /^---\r?\n(?<front>[\s\S]*?)\r?\n---/u.exec(text);
  if (!match) {
    return [];
  }
  return match.groups.front
    .split(/\r?\n/u)
    .map((line) =>
      /^\s*(?:"?[^":]+"?)\s*:\s*"?(?<type>[A-Za-z]+)"?\s*$/u.exec(line)
    )
    .filter(Boolean)
    .map((m) => m.groups.type.toLowerCase());
};

// Returns null when fine, otherwise a reason. `changes` maps added or edited
// change file paths to their contents.
export const checkMinecraftChange = ({ before, after, changes }) => {
  const old = minecraftOf(before);
  const now = minecraftOf(after);
  if (old === undefined || old === now) {
    return null;
  }
  const majors = [...changes]
    .filter(([, text]) => changeTypes(text).includes("major"))
    .map(([file]) => file);
  if (majors.length) {
    return null;
  }
  return `minecraft.version changed from ${old} to ${now ?? "(none)"}. Add a change file in .changeset/ with "default: major" describing the new Minecraft requirement (see docs/releases.md).`;
};

// ---------------------------------------------------------------------------
// Processes

const execFileAsync = promisify(execFile);

export const exec = async (command, args, options = {}) => {
  try {
    const { stdout, stderr } = await execFileAsync(command, args, {
      maxBuffer: 64 * 1024 * 1024,
      encoding: "buffer",
      ...options,
    });
    return {
      code: 0,
      signal: null,
      stdout,
      stderr: stderr.toString(),
      spawnError: null,
    };
  } catch (error) {
    // Failures of the command carry its output. Anything else, such as an
    // invalid argument, isn't a result.
    if (!("stdout" in error)) {
      throw error;
    }
    return {
      code: typeof error.code === "number" ? error.code : 1,
      signal: error.signal ?? null,
      stdout: error.stdout ?? Buffer.alloc(0),
      stderr: error.stderr?.toString() ?? "",
      spawnError: typeof error.code === "string" ? error.code : null,
    };
  }
};

const git = async (args, options) => {
  const result = await exec("git", args, options);
  if (result.code !== 0) {
    throw new Error(`git ${args.join(" ")} failed: ${result.stderr.trim()}`);
  }
  return result.stdout.toString();
};

// package/package.json inside an npm tarball.
export const tarballManifest = async (file) => {
  const result = await exec("tar", ["-xzOf", file, "package/package.json"]);
  if (result.code !== 0) {
    throw new Error(
      `${file} has no package/package.json: ${result.stderr.trim()}`
    );
  }
  return JSON.parse(result.stdout.toString());
};

// ---------------------------------------------------------------------------
// GitHub

export class HttpError extends Error {
  constructor(method, url, status, body) {
    super(`${method} ${url} returned ${status}: ${body.slice(0, 500)}`);
    this.name = "HttpError";
    this.status = status;
    this.body = body;
  }
}

const transientStatus = (status) =>
  status === 408 || status === 429 || status >= 500;

const missing = (error) => {
  if (error instanceof HttpError && error.status === 404) {
    return null;
  }
  throw error;
};

// The content-type header and encoded body of a GitHub request.
const encodeBody = (body, type) => {
  if (type) {
    return { contentType: { "content-type": type }, payload: body };
  }
  if (body === undefined) {
    return { contentType: {}, payload: undefined };
  }
  return {
    contentType: { "content-type": "application/json" },
    payload: JSON.stringify(body),
  };
};

export const githubClient = ({
  token = process.env.GITHUB_TOKEN,
  repo = process.env.GITHUB_REPOSITORY,
  api = process.env.GITHUB_API_URL || "https://api.github.com",
  fetch = globalThis.fetch,
  sleep = delay,
  log = console.log,
} = {}) => {
  if (!token) {
    throw new Error("GITHUB_TOKEN is not set");
  }
  if (!repo) {
    throw new Error("GITHUB_REPOSITORY is not set");
  }
  const headers = {
    authorization: `Bearer ${token}`,
    "x-github-api-version": "2022-11-28",
    "user-agent": "agent-minecraft-release",
  };

  // Idempotent requests are retried on transient failures. Writes aren't;
  // their callers re-read state instead.
  const request = async (
    method,
    url,
    {
      body,
      accept = "application/vnd.github+json",
      type,
      raw = false,
      retry = method === "GET" || method === "DELETE",
    } = {}
  ) => {
    const full = url.startsWith("http") ? url : `${api}${url}`;
    const { contentType, payload } = encodeBody(body, type);
    for (let attempt = 1; ; attempt += 1) {
      let response;
      try {
        response = await fetch(full, {
          method,
          headers: { ...headers, accept, ...contentType },
          body: payload,
        });
      } catch (error) {
        if (retry && attempt < 4) {
          log(`${method} ${full} failed (${error.message}); retrying`);
          await sleep(2000 * attempt);
          continue;
        }
        throw error;
      }
      if (response.ok) {
        if (response.status === 204) {
          return null;
        }
        return raw
          ? Buffer.from(await response.arrayBuffer())
          : response.json();
      }
      const text = await response.text();
      if (retry && transientStatus(response.status) && attempt < 4) {
        log(`${method} ${full} returned ${response.status}; retrying`);
        await sleep(2000 * attempt);
        continue;
      }
      throw new HttpError(method, full, response.status, text);
    }
  };
  const client = {
    repo,
    // The commit a tag points to, or null.
    async tagCommit(tag) {
      const ref = await request(
        "GET",
        `/repos/${repo}/git/ref/tags/${encodeURIComponent(tag)}`
      ).catch(missing);
      if (!ref) {
        return null;
      }
      let { object } = ref;
      while (object.type === "tag") {
        ({ object } = await request(
          "GET",
          `/repos/${repo}/git/tags/${object.sha}`
        ));
      }
      return object.sha;
    },
    async createTag(tag, sha) {
      await request("POST", `/repos/${repo}/git/refs`, {
        body: { ref: `refs/tags/${tag}`, sha },
      });
    },
    // The release for a tag, drafts included. GitHub's by-tag lookup skips
    // drafts, so this lists them.
    async findRelease(tag) {
      for (let page = 1; ; page += 1) {
        const releases = await request(
          "GET",
          `/repos/${repo}/releases?per_page=100&page=${page}`
        );
        const found = releases.find((r) => r.tag_name === tag);
        if (found) {
          return found;
        }
        if (releases.length < 100) {
          return null;
        }
      }
    },
    createRelease(data) {
      return request("POST", `/repos/${repo}/releases`, { body: data });
    },
    updateRelease(id, data) {
      return request("PATCH", `/repos/${repo}/releases/${id}`, {
        body: data,
        retry: true,
      });
    },
    async listAssets(id) {
      const assets = [];
      for (let page = 1; ; page += 1) {
        const batch = await request(
          "GET",
          `/repos/${repo}/releases/${id}/assets?per_page=100&page=${page}`
        );
        assets.push(...batch);
        if (batch.length < 100) {
          return assets;
        }
      }
    },
    uploadAsset(release, name, data) {
      const base = release.upload_url.replace(/\{.*\}$/u, "");
      return request("POST", `${base}?name=${encodeURIComponent(name)}`, {
        body: data,
        type: "application/octet-stream",
      });
    },
    async deleteAsset(id) {
      await request("DELETE", `/repos/${repo}/releases/assets/${id}`).catch(
        missing
      );
    },
    downloadAsset(id) {
      return request("GET", `/repos/${repo}/releases/assets/${id}`, {
        accept: "application/octet-stream",
        raw: true,
      });
    },
  };
  return client;
};

// Uploads an asset, tolerating an earlier attempt that GitHub accepted but
// didn't confirm. Uploads are retried only after the asset list shows none.
export const uploadOnce = async (
  github,
  release,
  name,
  data,
  { sleep = delay, log = console.log } = {}
) => {
  for (let attempt = 1; ; attempt += 1) {
    try {
      return await github.uploadAsset(release, name, data);
    } catch (error) {
      const assets = await github.listAssets(release.id);
      const existing = assets.find((a) => a.name === name);
      if (existing?.state === "uploaded") {
        const uploaded = await github.downloadAsset(existing.id);
        if (uploaded.equals(data)) {
          return existing;
        }
        throw new Error(`Draft already contains different bytes for ${name}`, {
          cause: error,
        });
      }
      if (existing) {
        await github.deleteAsset(existing.id);
      }
      if (attempt >= 3) {
        throw error;
      }
      log(`Uploading ${name} failed (${error.message}); retrying`);
      await sleep(3000 * attempt);
    }
  }
};

// ---------------------------------------------------------------------------
// npm

export class NpmError extends Error {
  constructor(message, { code = null, kind = "fatal" } = {}) {
    super(message);
    this.name = "NpmError";
    this.code = code;
    this.kind = kind;
  }
}

const TRANSIENT_CODES = new Set([
  "E408",
  "E429",
  "E500",
  "E502",
  "E503",
  "E504",
  "ECONNRESET",
  "ECONNREFUSED",
  "ETIMEDOUT",
  "ESOCKETTIMEDOUT",
  "EAI_AGAIN",
  "ENOTFOUND",
  "EPIPE",
  "ECONNABORTED",
  "EHOSTUNREACH",
  "ENETUNREACH",
]);

// Sorts an npm failure into exists (the registry already has this version),
// transient (worth retrying; may have been accepted) or fatal.
export const classifyNpm = (stderr, exitCode = 1, signal = null) => {
  const code =
    /npm (?:error|ERR!) code (?<code>\S+)/u.exec(stderr)?.groups.code ??
    /"code":\s*"(?<code>[^"]+)"/u.exec(stderr)?.groups.code ??
    null;
  if (
    /cannot publish over|previously published|EPUBLISHCONFLICT/iu.test(
      stderr
    ) ||
    code === "EPUBLISHCONFLICT"
  ) {
    return { kind: "exists", code };
  }
  if (
    signal ||
    (code && TRANSIENT_CODES.has(code)) ||
    /socket hang up|network timeout|ETIMEDOUT|ECONNRESET|EAI_AGAIN|\b50[234]\b.*(?:Bad Gateway|Service Unavailable|Gateway Time)/iu.test(
      stderr
    )
  ) {
    return { kind: "transient", code };
  }
  if (!code && exitCode !== 0 && !stderr.trim()) {
    return { kind: "transient", code };
  }
  return { kind: "fatal", code };
};

export const npmClient = ({
  npm = "npm",
  run = exec,
  env = process.env,
} = {}) => ({
  // dist.integrity of name@version as the registry serves it now, or null
  // when the package or version isn't visible.
  async integrity(name, version) {
    const result = await run(
      npm,
      [
        "view",
        `${name}@${version}`,
        "dist.integrity",
        "--json",
        "--prefer-online",
      ],
      {
        env,
      }
    );
    const stdout = result.stdout.toString().trim();
    if (result.code === 0) {
      if (!stdout) {
        throw new Error(`npm returned no integrity for ${name}@${version}`);
      }
      const value = JSON.parse(stdout);
      if (typeof value !== "string" || !value.startsWith("sha512-")) {
        throw new Error(`Invalid npm integrity for ${name}@${version}`);
      }
      return value;
    }
    const text = `${result.stderr}\n${stdout}`;
    if (/\bE404\b/u.test(text)) {
      return null;
    }
    const { kind, code } = classifyNpm(text, result.code, result.signal);
    throw new NpmError(
      `npm view ${name}@${version} failed: ${text.trim().slice(0, 800)}`,
      {
        code,
        kind: kind === "exists" ? "transient" : kind,
      }
    );
  },
  // npm adds provenance automatically for OIDC from a public repository.
  async publish(file, { tag = "latest" } = {}) {
    const result = await run(
      npm,
      [
        "publish",
        file,
        "--access",
        "public",
        "--fetch-retries=0",
        "--tag",
        tag,
        "--ignore-scripts",
      ],
      { env }
    );
    if (result.code === 0) {
      return;
    }
    const text = `${result.stderr}\n${result.stdout.toString()}`;
    const { kind, code } = classifyNpm(text, result.code, result.signal);
    throw new NpmError(
      `npm publish ${path.basename(file)} failed: ${text.trim().slice(0, 1500)}`,
      { code, kind }
    );
  },
});

// ---------------------------------------------------------------------------
// Commands

export const delay = (ms) => sleepFor(ms);

const readJson = async (file) => JSON.parse(await fs.readFile(file, "utf-8"));

export const state = async ({ github, manifest, headSha }) => {
  const { version } = manifest;
  const tag = tagFor(version);
  const [tagSha, release] = await Promise.all([
    github.tagCommit(tag),
    github.findRelease(tag),
  ]);
  const out = { version, tag, minecraft: minecraftOf(manifest) ?? "" };
  if (tagSha && release && !release.draft) {
    return { ...out, state: "released", sha: tagSha };
  }
  if (release && !release.draft) {
    throw new Error(
      `Release ${tag} is published but the tag is missing. Recreate the tag at the released commit.`
    );
  }
  // An existing tag means an earlier attempt passed its checks there: resume it.
  return {
    ...out,
    state: "release",
    sha: tagSha ?? headSha,
    resume: Boolean(tagSha || release),
  };
};

// Checks build/release against itself and returns what's in it.
export const verifyLocal = async (dir, manifest) => {
  const layout = releaseLayout(manifest.name, manifest.version);
  const files = new Map();
  const sums = parseSums(
    await fs.readFile(path.join(dir, "bin", "SHA256SUMS"), "utf-8")
  );
  files.set(
    "SHA256SUMS",
    await fs.readFile(path.join(dir, "bin", "SHA256SUMS"))
  );
  if (sums.size !== layout.binaries.length) {
    throw new Error(
      `SHA256SUMS lists ${[...sums.keys()].join(", ")}, expected ${layout.binaries.join(", ")}`
    );
  }
  for (const binary of layout.binaries) {
    const file = path.join(dir, "bin", binary);
    const stat = await fs.stat(file);
    // oxlint-disable-next-line no-bitwise -- tests the owner execute bit
    if (!(stat.mode & 0o100)) {
      throw new Error(`${file} is not executable`);
    }
    const data = await fs.readFile(file);
    if (sums.get(binary) !== sha256Of(data)) {
      throw new Error(`${binary} does not match SHA256SUMS`);
    }
    files.set(binary, data);
  }
  for (const pkg of layout.packages) {
    const file = path.join(dir, "npm", pkg.file);
    const packed = await tarballManifest(file);
    if (packed.name !== pkg.name || packed.version !== pkg.version) {
      throw new Error(
        `${pkg.file} contains ${packed.name}@${packed.version}, expected ${pkg.name}@${pkg.version}`
      );
    }
    if (packed.private) {
      throw new Error(`${pkg.file} is marked private`);
    }
    if (
      packed.scripts &&
      Object.keys(packed.scripts).some((s) =>
        /install|prepare|pack|publish/u.test(s)
      )
    ) {
      throw new Error(`${pkg.file} has lifecycle scripts`);
    }
    if (pkg.native) {
      const name = path.basename(pkg.file, ".tgz");
      const binary = await exec("tar", [
        "-xzOf",
        file,
        "package/bin/agent-minecraft",
      ]);
      if (binary.code !== 0 || !binary.stdout.equals(files.get(name))) {
        throw new Error(`${pkg.file} contains a different binary from ${name}`);
      }
    } else {
      for (const native of layout.packages.filter((p) => p.native)) {
        if (packed.optionalDependencies?.[native.name] !== pkg.version) {
          throw new Error(
            `${pkg.file} must depend on ${native.name} at exactly ${pkg.version}`
          );
        }
      }
    }
    files.set(pkg.asset, await fs.readFile(file));
  }
  return { layout, files };
};

export const stage = async ({
  github,
  dir,
  sha,
  manifest,
  changelog,
  log = console.log,
  sleep = delay,
}) => {
  const { version, name: root } = manifest;
  const tag = tagFor(version);
  const minecraft = minecraftOf(manifest);
  if (!minecraft) {
    throw new Error("package.json has no minecraft.version");
  }
  const { layout, files } = await verifyLocal(dir, manifest);

  // The tag is created only after this commit's build and tests passed, and
  // never moves: later attempts resume from it.
  const tagged = await github.tagCommit(tag);
  if (tagged && tagged !== sha) {
    throw new Error(
      `${tag} points to ${tagged}, not ${sha}. Releases resume from the tagged commit; see docs/releases.md.`
    );
  }
  if (!tagged) {
    try {
      await github.createTag(tag, sha);
      log(`Tagged ${sha} as ${tag}`);
    } catch (error) {
      const now = await github.tagCommit(tag);
      if (now !== sha) {
        throw error;
      }
    }
  }

  let release = await github.findRelease(tag);
  if (release && !release.draft) {
    throw new Error(`Release ${tag} is already published`);
  }
  if (!release) {
    const notes = changelogSection(changelog, version);
    if (notes === null) {
      log(`::warning::CHANGELOG.md has no section for ${version}`);
    }
    release = await github.createRelease({
      tag_name: tag,
      name: releaseName(root, version, minecraft),
      body: releaseBody({
        root,
        version,
        minecraft,
        java: manifest.minecraft?.java,
        notes,
      }),
      draft: true,
      prerelease: /-/u.test(version),
    });
    log(`Created draft release ${release.name}`);
  }

  // Staged artifacts are written once. After that, every attempt publishes
  // exactly those bytes, whatever later builds produce.
  const assets = await github.listAssets(release.id);
  const present = new Set(
    assets.filter((a) => a.state === "uploaded").map((a) => a.name)
  );
  if (layout.assets.every((name) => present.has(name))) {
    log(`Draft ${tag} already holds the staged artifacts; reusing them`);
    return { release, reused: true };
  }
  if (assets.some((a) => a.name.endsWith(".publish.json"))) {
    throw new Error(
      `Draft ${tag} records npm publishes but lacks some artifacts (${layout.assets.filter((n) => !present.has(n)).join(", ")}). See "Manual recovery" in docs/releases.md.`
    );
  }
  for (const asset of assets) {
    if (layout.assets.includes(asset.name)) {
      await github.deleteAsset(asset.id);
    }
  }
  for (const name of layout.assets) {
    await uploadOnce(github, release, name, files.get(name), { log, sleep });
    log(`Uploaded ${name}`);
  }
  return { release, reused: false };
};

// The draft's staged npm tarballs and publish records.
const stagedPackages = async (github, release, manifest) => {
  const layout = releaseLayout(manifest.name, manifest.version);
  const assets = await github.listAssets(release.id);
  const byName = new Map(assets.map((a) => [a.name, a]));
  const packages = [];
  for (const pkg of layout.packages) {
    const asset = byName.get(pkg.asset);
    if (!asset) {
      throw new Error(
        `Draft ${release.tag_name} has no ${pkg.asset}. Rerun the release from the build job.`
      );
    }
    const data = await github.downloadAsset(asset.id);
    const marker = byName.get(pkg.marker);
    let record = null;
    if (marker) {
      const recorded = await github.downloadAsset(marker.id);
      record = JSON.parse(recorded.toString());
    }
    packages.push({ ...pkg, data, integrity: integrityOf(data), record });
  }
  return { layout, packages, assets };
};

export class ConflictError extends Error {
  constructor(message) {
    super(message);
    this.name = "ConflictError";
  }
}

const viewIntegrity = async (npm, pkg, { sleep, log, attempts = 5 }) => {
  for (let attempt = 1; ; attempt += 1) {
    try {
      return await npm.integrity(pkg.name, pkg.version);
    } catch (error) {
      if (error.kind !== "transient" || attempt >= attempts) {
        throw error;
      }
      log(`${error.message}; retrying`);
      await sleep(5000 * attempt);
    }
  }
};

const conflict = (pkg, seen) =>
  new ConflictError(
    `npm has ${pkg.name}@${pkg.version} with ${seen}, but the staged tarball is ${pkg.integrity}. npm versions can't be replaced: see "Manual recovery" in docs/releases.md.`
  );

// Publishes one package unless npm already has it. Returns 'visible' when npm
// already serves the staged tarball, else 'accepted'.
export const ensurePublished = async ({
  npm,
  pkg,
  record,
  recordAttempt,
  sleep = delay,
  log = console.log,
}) => {
  const seen = await viewIntegrity(npm, pkg, { sleep, log });
  if (seen === pkg.integrity) {
    log(`${pkg.name}@${pkg.version} is already on npm`);
    return "visible";
  }
  if (seen) {
    throw conflict(pkg, seen);
  }
  if (record && record.integrity !== pkg.integrity) {
    throw new ConflictError(
      `An earlier attempt published ${pkg.name}@${pkg.version} with ${record.integrity}, but the staged tarball is ${pkg.integrity}`
    );
  }
  // A 404 is inconclusive during scanning. Even a lost response or a killed
  // runner must leave the next run read-only for this package.
  if (record) {
    log(
      `Already attempted ${pkg.name}@${pkg.version}. Waiting for visibility.`
    );
    return "pending";
  }
  await recordAttempt(pkg);
  try {
    log(`Publishing ${pkg.name}@${pkg.version}`);
    await npm.publish(pkg.file);
    return "accepted";
  } catch (error) {
    if (error.kind !== "exists" && error.kind !== "transient") {
      throw error;
    }
    log(`${error.message}\nChecking visibility before any further action.`);
    return "pending";
  }
};

// Waits until npm serves exactly the staged tarball. New versions can take a
// while to appear, e.g. while npm scans them.
export const waitVisible = async ({
  npm,
  pkg,
  timeoutMs,
  intervalMs = 15_000,
  sleep = delay,
  now = Date.now,
  log = console.log,
}) => {
  const deadline = now() + timeoutMs;
  for (;;) {
    let seen = null;
    try {
      seen = await npm.integrity(pkg.name, pkg.version);
    } catch (error) {
      if (error.kind !== "transient") {
        throw error;
      }
      log(error.message);
    }
    if (seen === pkg.integrity) {
      log(`${pkg.name}@${pkg.version} is visible on npm`);
      return;
    }
    if (seen) {
      throw conflict(pkg, seen);
    }
    if (now() >= deadline) {
      throw new Error(
        `${pkg.name}@${pkg.version} isn't visible on npm after ${Math.round(timeoutMs / 60_000)} minute(s). Rerun to continue checking visibility, or see docs/releases.md if npm rejected the publish.`
      );
    }
    await sleep(intervalMs);
  }
};

export const publish = async ({
  github,
  npm,
  manifest,
  workdir,
  timeoutMs,
  runId = process.env.GITHUB_RUN_ID,
  log = console.log,
  sleep = delay,
  now = Date.now,
}) => {
  const tag = tagFor(manifest.version);
  const release = await github.findRelease(tag);
  if (!release) {
    throw new Error(
      `There's no draft release for ${tag}. Run the build job first.`
    );
  }
  if (!release.draft) {
    log(`${tag} is already released`);
    return;
  }
  const { packages } = await stagedPackages(github, release, manifest);
  for (const pkg of packages) {
    pkg.file = path.join(workdir, pkg.file);
    await fs.writeFile(pkg.file, pkg.data);
  }
  const recordAttempt = async (pkg) => {
    const record = {
      name: pkg.name,
      version: pkg.version,
      integrity: pkg.integrity,
      attemptedAt: new Date(now()).toISOString(),
      runId: runId ?? null,
    };
    await uploadOnce(
      github,
      release,
      pkg.marker,
      Buffer.from(`${JSON.stringify(record, null, 2)}\n`),
      { sleep, log }
    );
  };
  const run = (pkg) =>
    ensurePublished({
      npm,
      pkg,
      record: pkg.record,
      recordAttempt,
      sleep,
      log,
    });
  const wait = (pkg) => waitVisible({ npm, pkg, timeoutMs, sleep, now, log });

  // The root package must never be visible before every platform package it
  // pins, or installs would fail.
  const natives = packages.filter((p) => p.native);
  const root = packages.find((p) => !p.native);
  const results = [];
  for (const pkg of natives) {
    results.push(await run(pkg));
  }
  await Promise.all(
    natives.map((pkg, i) => (results[i] === "visible" ? null : wait(pkg)))
  );
  if ((await run(root)) !== "visible") {
    await wait(root);
  }
};

export const finalize = async ({
  github,
  npm,
  manifest,
  log = console.log,
  sleep = delay,
}) => {
  const tag = tagFor(manifest.version);
  const release = await github.findRelease(tag);
  if (!release) {
    throw new Error(`There's no draft release for ${tag}`);
  }
  if (release.draft) {
    const { layout, packages, assets } = await stagedPackages(
      github,
      release,
      manifest
    );
    const names = new Set(assets.map((a) => a.name));
    for (const name of [...layout.binaries, "SHA256SUMS"]) {
      if (!names.has(name)) {
        throw new Error(`Draft ${tag} has no ${name}`);
      }
    }
    for (const pkg of packages) {
      const seen = await viewIntegrity(npm, pkg, { sleep, log });
      if (seen !== pkg.integrity) {
        throw new Error(
          `npm doesn't serve the staged ${pkg.name}@${pkg.version} (${seen ?? "not visible"}). Run the publish job first.`
        );
      }
    }
    await github.updateRelease(release.id, {
      draft: false,
      make_latest: /-/u.test(manifest.version) ? "false" : "true",
    });
    log(`Published ${release.name}`);
  }
  await cleanup({ github, manifest, log });
};

// Staging assets are only needed until the release is public.
export const cleanup = async ({ github, manifest, log = console.log }) => {
  const release = await github.findRelease(tagFor(manifest.version));
  if (!release || release.draft) {
    return;
  }
  for (const asset of await github.listAssets(release.id)) {
    if (!asset.name.startsWith(STAGING_PREFIX)) {
      continue;
    }
    try {
      await github.deleteAsset(asset.id);
      log(`Removed staging asset ${asset.name}`);
    } catch (error) {
      log(
        `::warning::Couldn't remove ${asset.name} from ${release.tag_name}: ${error.message}`
      );
    }
  }
};

// ---------------------------------------------------------------------------
// CLI

const writeOutputs = async (values) => {
  const lines = Object.entries(values)
    .map(([k, v]) => `${k}=${v}`)
    .join("\n");
  console.log(lines);
  if (process.env.GITHUB_OUTPUT) {
    await fs.appendFile(process.env.GITHUB_OUTPUT, `${lines}\n`);
  }
};

const main = async ([command, ...args]) => {
  const root = process.cwd();
  const manifest = () => readJson(path.join(root, "package.json"));
  switch (command) {
    case "state": {
      const result = await state({
        github: githubClient(),
        manifest: await manifest(),
        headSha: process.env.GITHUB_SHA,
      });
      if (result.resume) {
        console.log(
          `::notice::Resuming the release of ${result.tag} from ${result.sha}`
        );
      }
      await writeOutputs({
        state: result.state,
        version: result.version,
        tag: result.tag,
        sha: result.sha,
        minecraft: result.minecraft,
      });
      return;
    }
    case "check-changeset": {
      const [base] = args;
      if (!base) {
        throw new Error("usage: release.mjs check-changeset BASE");
      }
      const before = await exec("git", ["show", `${base}:package.json`]);
      if (before.code !== 0) {
        return;
      }
      const diff = await git([
        "diff",
        "--name-only",
        "--diff-filter=AMR",
        base,
        "HEAD",
        "--",
        ".changeset",
      ]);
      const changed = diff.split("\n").filter((f) => f.endsWith(".md"));
      const changes = new Map(
        await Promise.all(
          changed.map(async (f) => [
            f,
            await fs.readFile(path.join(root, f), "utf-8"),
          ])
        )
      );
      const reason = checkMinecraftChange({
        before: JSON.parse(before.stdout.toString()),
        after: await manifest(),
        changes,
      });
      if (reason) {
        throw new Error(reason);
      }
      console.log("Change files are consistent with minecraft.version");
      return;
    }
    case "stage": {
      const [dir, sha] = args;
      if (!dir || !sha) {
        throw new Error(
          "usage: release.mjs stage SOURCE_DIR SHA (run from the workflow checkout; SOURCE_DIR is the tagged checkout)"
        );
      }
      const source = path.resolve(dir);
      const revision = await git(["rev-parse", "HEAD"], { cwd: source });
      const head = revision.trim();
      if (head !== sha) {
        throw new Error(`${source} is at ${head}, expected ${sha}`);
      }
      const sourceManifest = await readJson(path.join(source, "package.json"));
      const changelog = await fs
        .readFile(path.join(source, "CHANGELOG.md"), "utf-8")
        .catch(() => "");
      await stage({
        github: githubClient(),
        dir: path.join(source, "build", "release"),
        sha,
        manifest: sourceManifest,
        changelog,
      });
      return;
    }
    case "publish": {
      const workdir = await fs.mkdtemp(
        path.join(process.env.RUNNER_TEMP || os.tmpdir(), "npm-release-")
      );
      const minutes = Number(process.env.NPM_VISIBLE_TIMEOUT_MINUTES || 45);
      await publish({
        github: githubClient(),
        npm: npmClient(),
        manifest: await manifest(),
        workdir,
        timeoutMs: minutes * 60_000,
      });
      return;
    }
    case "finalize": {
      await finalize({
        github: githubClient(),
        npm: npmClient(),
        manifest: await manifest(),
      });
      return;
    }
    case "cleanup": {
      await cleanup({ github: githubClient(), manifest: await manifest() });
      return;
    }
    default: {
      throw new Error(
        "usage: release.mjs state | check-changeset BASE | stage SOURCE_DIR SHA | publish | finalize | cleanup"
      );
    }
  }
};

if (process.argv[1] && path.resolve(process.argv[1]) === import.meta.filename) {
  try {
    await main(process.argv.slice(2));
  } catch (error) {
    console.error(`::error::${error.message.replaceAll("\n", "%0A")}`);
    process.exitCode = 1;
  }
}
