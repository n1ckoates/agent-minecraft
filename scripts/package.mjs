#!/usr/bin/env node
// Stage the npm release of agent-minecraft.
//
// Run after `./gradlew test installDist`, which writes the pins and Java
// components that the Go CLI embeds to cli/internal/bundle. This script
// cross-compiles cli/ with the same flags as the native Gradle build and
// writes:
//
//   build/release/bin/agent-minecraft-{darwin-arm64,darwin-x64,linux-x64}
//   build/release/bin/SHA256SUMS
//   build/release/npm/agent-minecraft.tgz
//   build/release/npm/agent-minecraft-{darwin-arm64,darwin-x64,linux-x64}.tgz
//
// The root package carries the Node launcher, README and skills, and
// depends on the platform packages at exactly its own version. Each platform
// package holds only its executable. Every manifest repeats the `minecraft`
// pins from the source package.json. No package has
// lifecycle scripts. Uses only the Node standard library.

import { execFile } from "node:child_process";
import { createHash } from "node:crypto";
import fs from "node:fs/promises";
import path from "node:path";
import { promisify } from "node:util";

import launcher from "../bin/agent-minecraft.cjs";

const run = promisify(execFile);

export const NAME = "agent-minecraft";
// Gradle writes these ignored files, which the embedded tag compiles in.
export const BUNDLE = [
  "package.json",
  "agent-minecraft-mod.jar",
  "preview.jar",
];
export const TARGETS = [
  { os: "darwin", cpu: "arm64", goos: "darwin", goarch: "arm64" },
  { os: "darwin", cpu: "x64", goos: "darwin", goarch: "amd64" },
  { os: "linux", cpu: "x64", goos: "linux", goarch: "amd64" },
];

// Fields copied from the source manifest into published manifests.
const SHARED_FIELDS = [
  "description",
  "license",
  "author",
  "contributors",
  "homepage",
  "repository",
  "bugs",
  "funding",
  "minecraft",
];
const ROOT_FIELDS = [...SHARED_FIELDS, "keywords", "engines"];
const SKIP_NAMES = new Set([".DS_Store", "Thumbs.db"]);

export const targetKey = (target) => `${target.os}-${target.cpu}`;
export const platformName = (target) =>
  launcher.platformPackage(targetKey(target));

const pick = (source, fields) => {
  const out = {};
  for (const field of fields) {
    if (source[field] !== undefined) {
      out[field] = source[field];
    }
  }
  return out;
};

export const checkSource = (source) => {
  if (source.name !== NAME) {
    throw new Error(`package.json name must be ${NAME}, found ${source.name}`);
  }
  if (
    typeof source.version !== "string" ||
    !/^\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?$/u.test(source.version)
  ) {
    throw new Error(
      `package.json version must be an exact semver version, found ${source.version}`
    );
  }
  if (!source.minecraft?.version) {
    throw new Error("package.json must declare minecraft.version");
  }
  if (source.bin?.[NAME] !== `bin/${NAME}.cjs`) {
    throw new Error(`package.json bin must map ${NAME} to bin/${NAME}.cjs`);
  }
  for (const field of [
    "dependencies",
    "peerDependencies",
    "bundleDependencies",
    "bundledDependencies",
  ]) {
    if (source[field] && Object.keys(source[field]).length) {
      throw new Error(
        `package.json ${field} must be empty; the launcher uses only the Node standard library`
      );
    }
  }
};

export const rootManifest = (source) => {
  checkSource(source);
  return {
    name: NAME,
    version: source.version,
    ...pick(source, ROOT_FIELDS),
    bin: { [NAME]: `bin/${NAME}.cjs` },
    files: ["bin/", "skills/"],
    optionalDependencies: Object.fromEntries(
      TARGETS.map((t) => [platformName(t), source.version])
    ),
  };
};

export const platformManifest = (source, target) => {
  checkSource(source);
  return {
    name: platformName(target),
    version: source.version,
    ...pick(source, SHARED_FIELDS),
    description: `The ${NAME} native CLI for ${target.os} ${target.cpu}. Install ${NAME} instead.`,
    os: [target.os],
    cpu: [target.cpu],
    files: [`bin/${NAME}`],
    preferUnplugged: true,
  };
};

// Pinned toolchain behaviour: these variables change the generated code.
const UNSET_GO_ENV = new Set([
  "GOFLAGS",
  "GOEXPERIMENT",
  "GOAMD64",
  "GOARM64",
  "GOARM",
  "GO386",
  "GOENV",
  "CC",
  "CGO_CFLAGS",
  "CGO_LDFLAGS",
]);

export const goEnv = (target, base = process.env) => {
  const env = Object.fromEntries(
    Object.entries(base).filter(([key]) => !UNSET_GO_ENV.has(key))
  );
  return {
    ...env,
    CGO_ENABLED: "0",
    GOOS: target.goos,
    GOARCH: target.goarch,
    GOWORK: "off",
    GOENV: "off",
    ...(target.goarch === "amd64" ? { GOAMD64: "v1" } : { GOARM64: "v8.0" }),
  };
};

export const goBuild = async ({ cli, target, output, go = "go" }) => {
  await run(
    go,
    [
      "build",
      "-buildvcs=false",
      "-tags",
      "embedded",
      "-trimpath",
      "-ldflags=-s -w",
      "-o",
      output,
      "./cmd/agent-minecraft",
    ],
    { cwd: cli, env: goEnv(target), maxBuffer: 16 * 1024 * 1024 }
  );
};

export const npmPack = async ({ dir, destination, npm = "npm" }) => {
  const { stdout } = await run(
    npm,
    ["pack", "--ignore-scripts", "--json", "--pack-destination", destination],
    {
      cwd: dir,
      maxBuffer: 16 * 1024 * 1024,
      env: { ...process.env, npm_config_ignore_scripts: "true" },
    }
  );
  const [result] = JSON.parse(stdout);
  return {
    file: path.join(destination, result.filename),
    integrity: result.integrity,
    shasum: result.shasum,
    files: result.files.map((f) => f.path),
  };
};

const exists = async (file) => {
  try {
    await fs.lstat(file);
    return true;
  } catch (error) {
    if (error.code === "ENOENT") {
      return false;
    }
    throw error;
  }
};

// Copy regular files and directories with normalised permissions. npm fixes
// timestamps, so only content, names and modes reach the tarball.
const copyTree = async (from, to) => {
  const stat = await fs.lstat(from);
  if (stat.isDirectory()) {
    await fs.mkdir(to, { recursive: true, mode: 0o755 });
    await fs.chmod(to, 0o755);
    const names = await fs.readdir(from);
    const entries = names.filter((name) => !SKIP_NAMES.has(name)).toSorted();
    for (const name of entries) {
      await copyTree(path.join(from, name), path.join(to, name));
    }
  } else if (stat.isFile()) {
    // oxlint-disable-next-line no-bitwise -- tests the execute permission bits
    await copyFile(from, to, stat.mode & 0o111 ? 0o755 : 0o644);
  } else {
    throw new Error(`${from} is not a regular file or directory`);
  }
};

const copyFile = async (from, to, mode) => {
  await fs.mkdir(path.dirname(to), { recursive: true, mode: 0o755 });
  await fs.copyFile(from, to);
  await fs.chmod(to, mode);
};

const writeJson = async (file, value) => {
  await fs.writeFile(file, `${JSON.stringify(value, null, 2)}\n`, {
    mode: 0o644,
  });
  await fs.chmod(file, 0o644);
};

const sha256 = async (file) =>
  createHash("sha256")
    .update(await fs.readFile(file))
    .digest("hex");

// Checks that the Gradle build left everything the packages need.
const checkInputs = async ({ root, cli, source }) => {
  if (!(await exists(path.join(cli, "go.mod")))) {
    throw new Error(`${path.join(cli, "go.mod")} is missing`);
  }
  const bundle = path.join(cli, "internal", "bundle");
  for (const name of BUNDLE) {
    if (!(await exists(path.join(bundle, name)))) {
      throw new Error(
        `${path.join(bundle, name)} is missing. Run ./gradlew test installDist first.`
      );
    }
  }
  // The binary embeds this copy, so it must match what is being published.
  const embedded = JSON.parse(
    await fs.readFile(path.join(bundle, "package.json"), "utf-8")
  );
  if (
    embedded.version !== source.version ||
    JSON.stringify(embedded.minecraft) !== JSON.stringify(source.minecraft)
  ) {
    throw new Error(
      `${path.join(bundle, "package.json")} is stale: its version or minecraft pins differ from package.json. Run ./gradlew test installDist again.`
    );
  }
  for (const required of ["README.md", "skills", `bin/${NAME}.cjs`]) {
    if (!(await exists(path.join(root, required)))) {
      throw new Error(`${path.join(root, required)} is missing`);
    }
  }
};

export const stage = async ({
  root = path.resolve(import.meta.dirname, ".."),
  release = path.join(root, "build", "release"),
  cli = path.join(root, "cli"),
  build = goBuild,
  pack = npmPack,
} = {}) => {
  const source = JSON.parse(
    await fs.readFile(path.join(root, "package.json"), "utf-8")
  );
  const manifest = rootManifest(source);
  await checkInputs({ root, cli, source });

  await fs.rm(release, { recursive: true, force: true });
  const binDir = path.join(release, "bin");
  const npmDir = path.join(release, "npm");
  const stageDir = path.join(release, "stage");
  const packDir = path.join(release, "pack");
  for (const dir of [binDir, npmDir, stageDir, packDir]) {
    await fs.mkdir(dir, { recursive: true });
  }

  // Native binaries. Builds run one at a time to keep logs and caches simple.
  const binaries = [];
  for (const target of TARGETS) {
    const output = path.join(binDir, `${NAME}-${targetKey(target)}`);
    await build({ cli, target, output });
    await fs.chmod(output, 0o755);
    binaries.push({ target, file: output, sha256: await sha256(output) });
  }
  const sums = binaries
    .map((b) => `${b.sha256}  ${path.basename(b.file)}\n`)
    .toSorted()
    .join("");
  await fs.writeFile(path.join(binDir, "SHA256SUMS"), sums);

  // Root package.
  const license = (await exists(path.join(root, "LICENSE")))
    ? "LICENSE"
    : undefined;
  const rootStage = path.join(stageDir, NAME);
  await fs.mkdir(path.join(rootStage, "bin"), { recursive: true, mode: 0o755 });
  await writeJson(path.join(rootStage, "package.json"), manifest);
  await copyFile(
    path.join(root, "README.md"),
    path.join(rootStage, "README.md"),
    0o644
  );
  await copyFile(
    path.join(root, "bin", `${NAME}.cjs`),
    path.join(rootStage, "bin", `${NAME}.cjs`),
    0o755
  );
  await copyTree(path.join(root, "skills"), path.join(rootStage, "skills"));
  if (license) {
    await copyFile(
      path.join(root, license),
      path.join(rootStage, license),
      0o644
    );
  }

  // Platform packages.
  const stages = [{ name: NAME, dir: rootStage }];
  for (const { target, file } of binaries) {
    const name = platformName(target);
    const dir = path.join(stageDir, path.basename(file));
    await fs.mkdir(path.join(dir, "bin"), { recursive: true, mode: 0o755 });
    await writeJson(
      path.join(dir, "package.json"),
      platformManifest(source, target)
    );
    await copyFile(file, path.join(dir, "bin", NAME), 0o755);
    if (license) {
      await copyFile(path.join(root, license), path.join(dir, license), 0o644);
    }
    stages.push({ name, dir });
  }

  const packages = [];
  for (const { name, dir } of stages) {
    const packed = await pack({ dir, destination: packDir });
    const file = path.join(npmDir, `${path.basename(dir)}.tgz`);
    await fs.rename(packed.file, file);
    packages.push({
      name,
      version: manifest.version,
      file,
      integrity: packed.integrity,
      shasum: packed.shasum,
      files: packed.files,
    });
  }
  await fs.rm(packDir, { recursive: true, force: true });
  return { version: manifest.version, binaries, packages };
};

const main = async () => {
  const result = await stage();
  const report = {
    version: result.version,
    binaries: result.binaries.map((b) => ({
      file: path.relative(process.cwd(), b.file),
      sha256: b.sha256,
    })),
    packages: result.packages.map((p) => ({
      name: p.name,
      file: path.relative(process.cwd(), p.file),
      integrity: p.integrity,
    })),
  };
  process.stdout.write(`${JSON.stringify(report, null, 2)}\n`);
};

if (process.argv[1] && path.resolve(process.argv[1]) === import.meta.filename) {
  try {
    await main();
  } catch (error) {
    process.stderr.write(
      `package: ${error.stderr?.toString().trim() || error.message}\n`
    );
    process.exitCode = 1;
  }
}
