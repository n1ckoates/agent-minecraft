// Tests for scripts/release.mjs with fake GitHub and npm clients. Nothing here
// talks to the network.
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { once } from "node:events";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { after, test } from "node:test";

import {
  ConflictError,
  NpmError,
  changeTypes,
  changelogSection,
  checkMinecraftChange,
  classifyNpm,
  cleanup,
  ensurePublished,
  finalize,
  githubClient,
  integrityOf,
  npmClient,
  parseSums,
  publish,
  releaseLayout,
  releaseName,
  sha256Of,
  stage,
  state,
  uploadOnce,
  verifyLocal,
  waitVisible,
} from "./release.mjs";

const VERSION = "0.2.0";
const MANIFEST = {
  name: "agent-minecraft",
  version: VERSION,
  minecraft: { version: "26.4", java: 25 },
};
const CHANGELOG =
  "# Changelog\n\n## 0.3.0\n\nLater.\n\n## 0.2.0\n\n### Features\n\nFirst release.\n\n## 0.1.0\n\nOld.\n";
const quiet = () => {};
const noSleep = async () => {};

// --- fakes -----------------------------------------------------------------

const fakeGithub = ({ tags = {}, releases = [] } = {}) => {
  let lastId = 99;
  const newId = () => {
    lastId += 1;
    return lastId;
  };
  const gh = {
    tags: { ...tags },
    releases,
    calls: [],
    // name -> number of failures (asset still lands if acceptAnyway)
    failUploads: new Map(),
    async tagCommit(tag) {
      return gh.tags[tag] ?? null;
    },
    async createTag(tag, sha) {
      gh.calls.push(["createTag", tag, sha]);
      if (gh.tags[tag]) {
        throw new Error("Reference already exists");
      }
      gh.tags[tag] = sha;
    },
    async findRelease(tag) {
      return gh.releases.find((r) => r.tag_name === tag) ?? null;
    },
    async createRelease(data) {
      const release = {
        id: newId(),
        assets: [],
        upload_url: "https://uploads/x{?name,label}",
        ...data,
      };
      gh.releases.push(release);
      gh.calls.push(["createRelease", data.tag_name]);
      return release;
    },
    async updateRelease(id, data) {
      const release = gh.releases.find((r) => r.id === id);
      Object.assign(release, data);
      gh.calls.push(["updateRelease", id, data]);
      return release;
    },
    async listAssets(id) {
      return gh.releases
        .find((r) => r.id === id)
        .assets.map(({ data, ...a }) => a);
    },
    async uploadAsset(release, name, data) {
      const target = gh.releases.find((r) => r.id === release.id);
      const fail = gh.failUploads.get(name);
      if (fail?.count > 0) {
        fail.count -= 1;
        if (fail.landed) {
          target.assets.push({
            id: newId(),
            name,
            size: data.length,
            state: "uploaded",
            data: Buffer.from(data),
          });
        }
        throw new Error("upload connection reset");
      }
      if (target.assets.some((a) => a.name === name)) {
        throw new Error(`422 ${name} already_exists`);
      }
      const asset = {
        id: newId(),
        name,
        size: data.length,
        state: "uploaded",
        data: Buffer.from(data),
      };
      target.assets.push(asset);
      gh.calls.push(["upload", name]);
      return asset;
    },
    async deleteAsset(id) {
      for (const r of gh.releases) {
        r.assets = r.assets.filter((a) => a.id !== id);
      }
      gh.calls.push(["delete", id]);
    },
    async downloadAsset(id) {
      for (const r of gh.releases) {
        const a = r.assets.find((x) => x.id === id);
        if (a) {
          return a.data;
        }
      }
      throw new Error(`no asset ${id}`);
    },
    asset(tag, name) {
      return gh.releases
        .find((r) => r.tag_name === tag)
        ?.assets.find((a) => a.name === name);
    },
  };
  return gh;
};

// A registry where publishes become visible after `delay` polls.
const fakeNpm = ({ delay = 0, registry = {} } = {}) => {
  const npm = {
    delay,
    // spec -> { integrity, polls }
    registry: { ...registry },
    published: [],
    attempts: [],
    // queued publish outcomes: 'ok' | Error | { accept: true, error }
    script: [],
    viewErrors: [],
    async integrity(name, version) {
      if (npm.viewErrors.length) {
        throw npm.viewErrors.shift();
      }
      const entry = npm.registry[`${name}@${version}`];
      if (!entry) {
        return null;
      }
      if (entry.polls > 0) {
        entry.polls -= 1;
        return null;
      }
      return entry.integrity;
    },
    async publish(file) {
      const data = await fs.readFile(file);
      const manifest = JSON.parse(
        execFileSync("tar", ["-xzOf", file, "package/package.json"])
      );
      const spec = `${manifest.name}@${manifest.version}`;
      npm.attempts.push(spec);
      const step = npm.script.shift() ?? "ok";
      const accept = () => {
        if (npm.registry[spec]) {
          throw new NpmError(
            "E403 You cannot publish over the previously published versions",
            {
              code: "E403",
              kind: "exists",
            }
          );
        }
        npm.registry[spec] = { integrity: integrityOf(data), polls: npm.delay };
        npm.published.push(spec);
      };
      if (step === "ok") {
        return accept();
      }
      if (step.accept) {
        accept();
      }
      throw step.error ?? step;
    },
  };
  return npm;
};

const scratch = await fs.mkdtemp(path.join(os.tmpdir(), "release-tests-"));
after(() => fs.rm(scratch, { recursive: true, force: true }));
const tempdir = async () => fs.mkdtemp(path.join(scratch, "case-"));

const packTarball = async (file, manifest, binary) => {
  const dir = await tempdir();
  await fs.mkdir(path.join(dir, "package"));
  await fs.writeFile(
    path.join(dir, "package", "package.json"),
    JSON.stringify(manifest)
  );
  if (binary) {
    await fs.mkdir(path.join(dir, "package", "bin"));
    await fs.copyFile(
      binary,
      path.join(dir, "package", "bin", "agent-minecraft")
    );
  }
  execFileSync("tar", ["-czf", file, "-C", dir, "package"]);
};

// A build/release directory as scripts/package.mjs writes it.
const buildRelease = async ({ version = VERSION, seed = "a", mutate } = {}) => {
  const dir = await tempdir();
  await fs.mkdir(path.join(dir, "bin"), { recursive: true });
  await fs.mkdir(path.join(dir, "npm"), { recursive: true });
  const layout = releaseLayout("agent-minecraft", version);
  let sums = "";
  for (const binary of layout.binaries) {
    const data = Buffer.from(`${binary} ${seed}`);
    await fs.writeFile(path.join(dir, "bin", binary), data, { mode: 0o755 });
    sums += `${sha256Of(data)}  ${binary}\n`;
  }
  await fs.writeFile(path.join(dir, "bin", "SHA256SUMS"), sums);
  for (const pkg of layout.packages) {
    const manifest = { name: pkg.name, version, description: seed };
    if (!pkg.native) {
      manifest.optionalDependencies = Object.fromEntries(
        layout.packages.filter((p) => p.native).map((p) => [p.name, version])
      );
    }
    await mutate?.(pkg, manifest);
    await packTarball(
      path.join(dir, "npm", pkg.file),
      manifest,
      pkg.native && path.join(dir, "bin", path.basename(pkg.file, ".tgz"))
    );
  }
  return dir;
};

const stagedRelease = async (options) => {
  const github = fakeGithub();
  const dir = await buildRelease(options);
  await stage({
    github,
    dir,
    sha: "abc",
    manifest: MANIFEST,
    changelog: CHANGELOG,
    log: quiet,
    sleep: noSleep,
  });
  return { github, dir };
};

const publishArgs = (github, npm, workdir, extra = {}) => ({
  github,
  npm,
  manifest: MANIFEST,
  workdir,
  timeoutMs: 60_000,
  log: quiet,
  sleep: noSleep,
  runId: "1",
  ...extra,
});

// --- pure helpers ------------------------------------------------------------

test("layout names the platform packages, staging assets and binaries", () => {
  const layout = releaseLayout("agent-minecraft", VERSION);
  assert.deepEqual(
    layout.packages.map((p) => p.name),
    [
      "@agent-minecraft/darwin-arm64",
      "@agent-minecraft/darwin-x64",
      "@agent-minecraft/linux-x64",
      "agent-minecraft",
    ]
  );
  assert.equal(layout.packages.at(-1).asset, "npm-agent-minecraft.tgz");
  assert.equal(
    layout.packages[0].marker,
    "npm-agent-minecraft-darwin-arm64.publish.json"
  );
  assert.ok(layout.assets.includes("SHA256SUMS"));
  assert.ok(layout.assets.includes("agent-minecraft-linux-x64"));
});

test("release name includes the Minecraft version", () => {
  assert.equal(
    releaseName("agent-minecraft", "0.2.0", "26.4"),
    "agent-minecraft 0.2.0 for Minecraft 26.4"
  );
});

test("changelog section stops at the next version", () => {
  assert.equal(
    changelogSection(CHANGELOG, "0.2.0"),
    "### Features\n\nFirst release."
  );
  assert.equal(changelogSection(CHANGELOG, "0.2"), null);
  assert.equal(changelogSection(CHANGELOG, "9.9.9"), null);
});

test("SHA256SUMS parsing rejects malformed lines", () => {
  assert.equal(
    parseSums(`${"a".repeat(64)}  file\n`).get("file"),
    "a".repeat(64)
  );
  assert.throws(() => parseSums("nonsense\n"));
});

test("a changed minecraft.version needs a major change file", () => {
  const before = { minecraft: { version: "26.4" } };
  const changed = { minecraft: { version: "26.5" } };
  const minor = [".changeset/a.md", "---\ndefault: minor\n---\n\n# Thing\n"];
  const major = [
    ".changeset/b.md",
    '---\n"agent-minecraft": major\n---\n\n# Minecraft 26.5\n',
  ];
  assert.match(
    checkMinecraftChange({ before, after: changed, changes: new Map([minor]) }),
    /26\.4 to 26\.5/u
  );
  assert.equal(
    checkMinecraftChange({
      before,
      after: changed,
      changes: new Map([minor, major]),
    }),
    null
  );
  assert.equal(
    checkMinecraftChange({ before, after: before, changes: new Map() }),
    null
  );
  assert.equal(
    checkMinecraftChange({ before: {}, after: changed, changes: new Map() }),
    null
  );
  assert.deepEqual(changeTypes("---\ndefault: Major\n---\n"), ["major"]);
  assert.deepEqual(changeTypes("# no front matter"), []);
});

test("npm failures are classified", () => {
  assert.equal(
    classifyNpm(
      "npm error code E403\nnpm error 403 You cannot publish over the previously published versions: 0.2.0."
    ).kind,
    "exists"
  );
  assert.equal(classifyNpm("npm error code EPUBLISHCONFLICT").kind, "exists");
  assert.equal(
    classifyNpm("npm error code E503\nService Unavailable").kind,
    "transient"
  );
  assert.equal(classifyNpm("npm error code ECONNRESET").kind, "transient");
  assert.equal(classifyNpm("", 1, "SIGTERM").kind, "transient");
  assert.equal(
    classifyNpm(
      "npm error code E404\nnpm error 404 Not Found - PUT https://registry.npmjs.org/x"
    ).kind,
    "fatal"
  );
  assert.equal(classifyNpm("npm error code ENEEDAUTH").kind, "fatal");
  assert.equal(
    classifyNpm("npm error code E403\nnpm error 403 Forbidden").kind,
    "fatal"
  );
});

// --- npm client against a fake CLI ----------------------------------------------

const fakeRun = (results) => {
  const calls = [];
  const run = async (cmd, args) => {
    calls.push([cmd, ...args]);
    const r = results.shift();
    return {
      code: 0,
      signal: null,
      stderr: "",
      ...r,
      stdout: Buffer.from(r.stdout ?? ""),
    };
  };
  return { run, calls };
};

test("npm client reads integrity and treats missing versions as absent", async () => {
  const { run, calls } = fakeRun([
    { stdout: '"sha512-abc"' },
    { stdout: "" },
    { code: 1, stderr: "npm error code E404\nnpm error 404 Not Found" },
    { code: 1, stderr: "npm error code E503" },
  ]);
  const npm = npmClient({ run });
  assert.equal(await npm.integrity("agent-minecraft", VERSION), "sha512-abc");
  await assert.rejects(
    npm.integrity("agent-minecraft", VERSION),
    /no integrity/u
  );
  assert.equal(await npm.integrity("agent-minecraft", VERSION), null);
  await assert.rejects(
    npm.integrity("agent-minecraft", VERSION),
    (e) => e.kind === "transient"
  );
  assert.deepEqual(calls[0], [
    "npm",
    "view",
    "agent-minecraft@0.2.0",
    "dist.integrity",
    "--json",
    "--prefer-online",
  ]);
});

test("npm client publishes public tarballs with no automatic PUT retries", async () => {
  const { run, calls } = fakeRun([
    {},
    {
      code: 1,
      stderr:
        "npm error code E403\nnpm error 403 You cannot publish over the previously published versions",
    },
  ]);
  const npm = npmClient({ run });
  await npm.publish("/x/a.tgz");
  assert.deepEqual(calls[0], [
    "npm",
    "publish",
    "/x/a.tgz",
    "--access",
    "public",
    "--fetch-retries=0",
    "--tag",
    "latest",
    "--ignore-scripts",
  ]);
  await assert.rejects(npm.publish("/x/a.tgz"), (e) => e.kind === "exists");
});

// --- GitHub client against a fake fetch -----------------------------------------

const json = (status, body) => ({
  ok: status < 300,
  status,
  json: async () => body,
  text: async () => JSON.stringify(body),
});

test("GitHub client finds draft releases by tag, dereferences tags and retries reads", async () => {
  const requests = [];
  let flaky = 1;
  const fetch = async (url, init) => {
    requests.push([init.method, url]);
    if (url.endsWith("/git/ref/tags/v0.2.0")) {
      return json(200, { object: { type: "tag", sha: "tagobj" } });
    }
    if (url.endsWith("/git/tags/tagobj")) {
      return json(200, { object: { type: "commit", sha: "c0ffee" } });
    }
    if (url.endsWith("/git/ref/tags/v9.9.9")) {
      return json(404, { message: "Not Found" });
    }
    if (url.includes("/releases?")) {
      if (flaky > 0) {
        flaky -= 1;
        return json(502, {});
      }
      return json(200, [
        { id: 1, tag_name: "v0.1.0", draft: false },
        { id: 2, tag_name: "v0.2.0", draft: true },
      ]);
    }
    throw new Error(`unexpected ${url}`);
  };
  const gh = githubClient({
    token: "t",
    repo: "n1ckoates/agent-minecraft",
    fetch,
    sleep: noSleep,
    log: quiet,
  });
  assert.equal(await gh.tagCommit("v0.2.0"), "c0ffee");
  assert.equal(await gh.tagCommit("v9.9.9"), null);
  const found = await gh.findRelease("v0.2.0");
  assert.equal(found.id, 2);
  assert.equal(requests.filter(([, u]) => u.includes("/releases?")).length, 2);
});

test("uploads that GitHub accepted without confirming are not repeated", async () => {
  const github = fakeGithub();
  const release = await github.createRelease({
    tag_name: "v0.2.0",
    draft: true,
  });
  github.failUploads.set("a", { count: 1, landed: true });
  github.failUploads.set("b", { count: 1, landed: false });
  await uploadOnce(github, release, "a", Buffer.from("aa"), {
    sleep: noSleep,
    log: quiet,
  });
  await uploadOnce(github, release, "b", Buffer.from("bb"), {
    sleep: noSleep,
    log: quiet,
  });
  assert.deepEqual(release.assets.map((a) => a.name).toSorted(), ["a", "b"]);
});

// --- state ---------------------------------------------------------------------

test("state: no tag releases from the pushed commit", async () => {
  const result = await state({
    github: fakeGithub(),
    manifest: MANIFEST,
    headSha: "head",
  });
  assert.deepEqual(result, {
    version: VERSION,
    tag: "v0.2.0",
    minecraft: "26.4",
    state: "release",
    sha: "head",
    resume: false,
  });
});

test("state: an incomplete tag resumes from the tagged commit", async () => {
  const github = fakeGithub({
    tags: { "v0.2.0": "tagged" },
    releases: [{ id: 1, tag_name: "v0.2.0", draft: true, assets: [] }],
  });
  const result = await state({ github, manifest: MANIFEST, headSha: "head" });
  assert.equal(result.state, "release");
  assert.equal(result.sha, "tagged");
  assert.equal(result.resume, true);
});

test("state: a tag with a published release is released", async () => {
  const github = fakeGithub({
    tags: { "v0.2.0": "tagged" },
    releases: [{ id: 1, tag_name: "v0.2.0", draft: false, assets: [] }],
  });
  const result = await state({ github, manifest: MANIFEST, headSha: "head" });
  assert.equal(result.state, "released");
});

// --- stage ---------------------------------------------------------------------

test("verifyLocal rejects inconsistent builds", async () => {
  const good = await buildRelease();
  await verifyLocal(good, MANIFEST);

  const wrongVersion = await buildRelease({
    mutate: (pkg, m) => {
      if (pkg.native) {
        m.version = "0.1.9";
      }
    },
  });
  await assert.rejects(
    verifyLocal(wrongVersion, MANIFEST),
    /expected @agent-minecraft\/darwin-arm64@0\.2\.0/u
  );

  const loosePin = await buildRelease({
    mutate: (pkg, m) => {
      if (!pkg.native) {
        m.optionalDependencies["@agent-minecraft/linux-x64"] = "^0.2.0";
      }
    },
  });
  await assert.rejects(verifyLocal(loosePin, MANIFEST), /exactly 0\.2\.0/u);

  const scripts = await buildRelease({
    mutate: (pkg, m) => {
      m.scripts = { postinstall: "x" };
    },
  });
  await assert.rejects(verifyLocal(scripts, MANIFEST), /lifecycle scripts/u);

  const replaced = await buildRelease({ seed: "other" });
  await fs.copyFile(
    path.join(replaced, "npm", "agent-minecraft-linux-x64.tgz"),
    path.join(good, "npm", "agent-minecraft-linux-x64.tgz")
  );
  await assert.rejects(verifyLocal(good, MANIFEST), /different binary/u);

  const tampered = await buildRelease();
  await fs.writeFile(
    path.join(tampered, "bin", "agent-minecraft-linux-x64"),
    "other",
    { mode: 0o755 }
  );
  await assert.rejects(
    verifyLocal(tampered, MANIFEST),
    /does not match SHA256SUMS/u
  );
});

test("stage tags the commit and uploads every artifact to a draft", async () => {
  const { github } = await stagedRelease();
  assert.equal(github.tags["v0.2.0"], "abc");
  const [release] = github.releases;
  assert.equal(release.draft, true);
  assert.equal(release.name, "agent-minecraft 0.2.0 for Minecraft 26.4");
  assert.match(release.body, /Minecraft Java Edition 26\.4 and Java 25/u);
  assert.match(release.body, /First release\./u);
  assert.doesNotMatch(release.body, /Later\./u);
  assert.deepEqual(
    release.assets.map((a) => a.name).toSorted(),
    releaseLayout("agent-minecraft", VERSION).assets.toSorted()
  );
});

test("stage reuses a complete draft instead of uploading a rebuild", async () => {
  const { github } = await stagedRelease({ seed: "first" });
  const before = github.asset("v0.2.0", "npm-agent-minecraft.tgz").data;
  const rebuilt = await buildRelease({ seed: "second" });
  const result = await stage({
    github,
    dir: rebuilt,
    sha: "abc",
    manifest: MANIFEST,
    changelog: CHANGELOG,
    log: quiet,
    sleep: noSleep,
  });
  assert.equal(result.reused, true);
  assert.deepEqual(
    github.asset("v0.2.0", "npm-agent-minecraft.tgz").data,
    before
  );
});

test("stage replaces a partial upload when nothing was published", async () => {
  const github = fakeGithub({ tags: { "v0.2.0": "abc" } });
  const release = await github.createRelease({
    tag_name: "v0.2.0",
    draft: true,
  });
  await github.uploadAsset(release, "SHA256SUMS", Buffer.from("stale"));
  const dir = await buildRelease();
  await stage({
    github,
    dir,
    sha: "abc",
    manifest: MANIFEST,
    changelog: CHANGELOG,
    log: quiet,
    sleep: noSleep,
  });
  assert.notEqual(
    github.asset("v0.2.0", "SHA256SUMS").data.toString(),
    "stale"
  );
  assert.equal(github.releases.length, 1);
});

test("stage refuses a partial draft that records publishes", async () => {
  const github = fakeGithub({ tags: { "v0.2.0": "abc" } });
  const release = await github.createRelease({
    tag_name: "v0.2.0",
    draft: true,
  });
  await github.uploadAsset(
    release,
    "npm-agent-minecraft-linux-x64.publish.json",
    Buffer.from("{}")
  );
  await assert.rejects(
    stage({
      github,
      dir: await buildRelease(),
      sha: "abc",
      manifest: MANIFEST,
      changelog: CHANGELOG,
      log: quiet,
    }),
    /Manual recovery/u
  );
});

test("stage never moves an existing tag", async () => {
  const github = fakeGithub({ tags: { "v0.2.0": "other" } });
  await assert.rejects(
    stage({
      github,
      dir: await buildRelease(),
      sha: "abc",
      manifest: MANIFEST,
      changelog: CHANGELOG,
      log: quiet,
    }),
    /points to other/u
  );
  assert.equal(github.releases.length, 0);
});

// --- publish -------------------------------------------------------------------

test("publish releases every platform package before the root", async () => {
  const { github } = await stagedRelease();
  const npm = fakeNpm({ delay: 2 });
  const order = [];
  const integrity = npm.integrity.bind(npm);
  npm.integrity = async (name, version) => {
    const value = await integrity(name, version);
    if (value) {
      order.push(`visible ${name}`);
    }
    return value;
  };
  const publishOne = npm.publish.bind(npm);
  npm.publish = async (file) => {
    order.push(`publish ${path.basename(file)}`);
    return publishOne(file);
  };
  await publish(publishArgs(github, npm, await tempdir()));

  assert.equal(npm.published.length, 4);
  const rootPublish = order.indexOf("publish agent-minecraft.tgz");
  for (const name of releaseLayout("agent-minecraft", VERSION)
    .packages.filter((p) => p.native)
    .map((p) => p.name)) {
    assert.ok(
      order.includes(`visible ${name}`) &&
        order.indexOf(`visible ${name}`) < rootPublish,
      `${name} visible before root`
    );
  }
  assert.ok(order.includes("visible agent-minecraft"));
  // A durable record precedes each publish.
  const record = JSON.parse(
    github.asset("v0.2.0", "npm-agent-minecraft.publish.json").data
  );
  assert.equal(
    record.integrity,
    integrityOf(github.asset("v0.2.0", "npm-agent-minecraft.tgz").data)
  );
});

test("publish resumes without republishing accepted packages", async () => {
  const { github } = await stagedRelease();
  const npm = fakeNpm();
  // The runner loses a response just after the second package lands.
  npm.script = ["ok", { accept: true, error: new Error("runner lost") }];
  await assert.rejects(
    publish(publishArgs(github, npm, await tempdir())),
    /runner lost/u
  );
  assert.equal(npm.published.length, 2);

  await publish(publishArgs(github, npm, await tempdir()));
  assert.equal(npm.published.length, 4);
  assert.equal(new Set(npm.published).size, 4);
});

test("publish waits out an ambiguous failure that npm accepted", async () => {
  const { github } = await stagedRelease();
  const npm = fakeNpm({ delay: 3 });
  // Accepted, but the client saw a timeout. Poll without sending a second PUT.
  npm.script = [
    { accept: true, error: new NpmError("ETIMEDOUT", { kind: "transient" }) },
  ];
  await publish(publishArgs(github, npm, await tempdir()));
  assert.equal(npm.published.length, 4);
  assert.deepEqual(npm.attempts, npm.published);
});

test("retrying during a scan only polls, including when a publish response was lost", async () => {
  const { github } = await stagedRelease();
  const npm = fakeNpm({ delay: 1000 });
  npm.script = [
    { accept: true, error: new NpmError("E503", { kind: "transient" }) },
  ];
  npm.viewErrors = [new NpmError("ECONNRESET", { kind: "transient" })];
  let clock = 0;
  const args = publishArgs(github, npm, await tempdir(), {
    now: () => clock,
    sleep: async (ms) => {
      clock += ms;
    },
  });
  for (let i = 0; i < 2; i += 1) {
    await assert.rejects(publish(args), /isn't visible/u);
    assert.equal(npm.attempts.length, 3);
  }
  for (const entry of Object.values(npm.registry)) {
    entry.polls = 0;
  }
  await assert.rejects(publish(args), /isn't visible/u);
  await assert.rejects(publish(args), /isn't visible/u);
  assert.equal(npm.attempts.length, 4);
  assert.deepEqual(npm.attempts, npm.published);
});

test("publish stops on a conflicting version on npm", async () => {
  const { github } = await stagedRelease();
  const npm = fakeNpm({
    registry: {
      "@agent-minecraft/linux-x64@0.2.0": {
        integrity: "sha512-other",
        polls: 0,
      },
    },
  });
  await assert.rejects(
    publish(publishArgs(github, npm, await tempdir())),
    ConflictError
  );
  assert.ok(!npm.published.includes("agent-minecraft@0.2.0"));
});

test("publish stops on fatal npm errors without touching the root", async () => {
  const { github } = await stagedRelease();
  const npm = fakeNpm();
  npm.script = [new NpmError("E404 Not Found - PUT", { kind: "fatal" })];
  await assert.rejects(
    publish(publishArgs(github, npm, await tempdir())),
    /E404/u
  );
  assert.equal(npm.published.length, 0);
});

test("publish times out while a version is still pending, then resumes", async () => {
  const { github } = await stagedRelease();
  const npm = fakeNpm({ delay: 1000 });
  let clock = 0;
  const args = publishArgs(github, npm, await tempdir(), {
    now: () => clock,
    sleep: async (ms) => {
      clock += ms;
    },
  });
  await assert.rejects(publish(args), /isn't visible on npm after 1 minute/u);
  assert.equal(npm.published.length, 3);
  assert.ok(!npm.published.includes("agent-minecraft@0.2.0"));

  // npm finished scanning.
  npm.delay = 0;
  for (const entry of Object.values(npm.registry)) {
    entry.polls = 0;
  }
  await publish(args);
  assert.equal(npm.published.length, 4);
});

test("ensurePublished refuses a tarball that differs from an earlier attempt", async () => {
  const pkg = {
    name: "x",
    version: VERSION,
    integrity: "sha512-new",
    file: "/x.tgz",
  };
  await assert.rejects(
    ensurePublished({
      npm: fakeNpm(),
      pkg,
      record: { integrity: "sha512-old" },
      recordAttempt: assert.fail,
      log: quiet,
    }),
    ConflictError
  );
});

test("waitVisible fails fast on a conflict", async () => {
  const npm = fakeNpm({
    registry: { "x@0.2.0": { integrity: "sha512-other", polls: 1 } },
  });
  await assert.rejects(
    waitVisible({
      npm,
      pkg: { name: "x", version: VERSION, integrity: "sha512-mine" },
      timeoutMs: 1e9,
      sleep: noSleep,
      log: quiet,
    }),
    ConflictError
  );
});

// --- finalize ------------------------------------------------------------------

test("finalize publishes the release only once npm serves every package", async () => {
  const { github } = await stagedRelease();
  const npm = fakeNpm();
  await assert.rejects(
    finalize({ github, npm, manifest: MANIFEST, log: quiet, sleep: noSleep }),
    /Run the publish job first/u
  );
  assert.equal(github.releases[0].draft, true);

  await publish(publishArgs(github, npm, await tempdir()));
  await finalize({
    github,
    npm,
    manifest: MANIFEST,
    log: quiet,
    sleep: noSleep,
  });
  const [release] = github.releases;
  assert.equal(release.draft, false);
  assert.equal(release.make_latest, "true");
  assert.deepEqual(
    release.assets.map((a) => a.name).toSorted(),
    [
      ...releaseLayout("agent-minecraft", VERSION).binaries,
      "SHA256SUMS",
    ].toSorted()
  );

  // Rerunning is harmless.
  await finalize({
    github,
    npm,
    manifest: MANIFEST,
    log: quiet,
    sleep: noSleep,
  });
  await cleanup({ github, manifest: MANIFEST, log: quiet });
});

// --- GitHub client over HTTP ---------------------------------------------------

test("GitHub client stages and downloads assets over HTTP", async () => {
  const http = await import("node:http");
  const store = { refs: {}, releases: [], assets: [] };
  let nextId = 1;
  const newId = () => {
    nextId += 1;
    return nextId - 1;
  };
  const server = http.createServer(async (req, res) => {
    const chunks = [];
    for await (const chunk of req) {
      chunks.push(chunk);
    }
    const body = Buffer.concat(chunks);
    const url = new URL(req.url, "http://x");
    const send = (status, value) => {
      res.writeHead(status, { "content-type": "application/json" });
      res.end(JSON.stringify(value));
    };
    assert.equal(req.headers.authorization, "Bearer secret");
    if (req.method === "POST" && url.pathname === "/repos/o/r/git/refs") {
      const { ref, sha } = JSON.parse(body);
      if (store.refs[ref]) {
        return send(422, { message: "Reference already exists" });
      }
      store.refs[ref] = sha;
      return send(201, {});
    }
    if (
      req.method === "GET" &&
      url.pathname.startsWith("/repos/o/r/git/ref/tags/")
    ) {
      const sha =
        store.refs[
          `refs/tags/${decodeURIComponent(url.pathname.split("/").pop())}`
        ];
      return sha
        ? send(200, { object: { type: "commit", sha } })
        : send(404, {});
    }
    if (req.method === "POST" && url.pathname === "/repos/o/r/releases") {
      const releaseId = newId();
      const release = {
        id: releaseId,
        ...JSON.parse(body),
        upload_url: `http://127.0.0.1:${server.address().port}/upload/${releaseId}/assets{?name,label}`,
      };
      store.releases.push(release);
      return send(201, release);
    }
    if (req.method === "GET" && url.pathname === "/repos/o/r/releases") {
      return send(200, store.releases);
    }
    if (req.method === "POST" && url.pathname.startsWith("/upload/")) {
      assert.equal(req.headers["content-type"], "application/octet-stream");
      const asset = {
        id: newId(),
        release: Number(url.pathname.split("/")[2]),
        name: url.searchParams.get("name"),
        size: body.length,
        state: "uploaded",
        data: body,
      };
      store.assets.push(asset);
      return send(201, { id: asset.id, name: asset.name });
    }
    if (
      req.method === "GET" &&
      /^\/repos\/o\/r\/releases\/\d+\/assets$/u.test(url.pathname)
    ) {
      const release = Number(url.pathname.split("/")[5]);
      return send(
        200,
        store.assets
          .filter((a) => a.release === release)
          .map(({ data, ...a }) => a)
      );
    }
    if (
      req.method === "GET" &&
      url.pathname.startsWith("/repos/o/r/releases/assets/")
    ) {
      assert.equal(req.headers.accept, "application/octet-stream");
      const asset = store.assets.find(
        (a) => a.id === Number(url.pathname.split("/").pop())
      );
      res.writeHead(200, { "content-type": "application/octet-stream" });
      return res.end(asset.data);
    }
    if (
      req.method === "DELETE" &&
      url.pathname.startsWith("/repos/o/r/releases/assets/")
    ) {
      store.assets = store.assets.filter(
        (a) => a.id !== Number(url.pathname.split("/").pop())
      );
      res.writeHead(204);
      return res.end();
    }
    send(404, { message: `unexpected ${req.method} ${req.url}` });
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  try {
    const github = githubClient({
      token: "secret",
      repo: "o/r",
      api: `http://127.0.0.1:${server.address().port}`,
      sleep: noSleep,
      log: quiet,
    });
    const dir = await buildRelease();
    await stage({
      github,
      dir,
      sha: "abc",
      manifest: MANIFEST,
      changelog: CHANGELOG,
      log: quiet,
      sleep: noSleep,
    });
    assert.equal(await github.tagCommit("v0.2.0"), "abc");
    const release = await github.findRelease("v0.2.0");
    const assets = await github.listAssets(release.id);
    assert.equal(
      assets.length,
      releaseLayout("agent-minecraft", VERSION).assets.length
    );
    const sums = assets.find((a) => a.name === "SHA256SUMS");
    assert.deepEqual(
      await github.downloadAsset(sums.id),
      await fs.readFile(path.join(dir, "bin", "SHA256SUMS"))
    );
    await assert.rejects(
      github.createTag("v0.2.0", "abc"),
      (e) => e.status === 422
    );
  } finally {
    server.close();
  }
});
