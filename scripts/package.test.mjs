// Offline tests for the release staging script and the npm launcher.
// Run with: node --test scripts/package.test.mjs

import assert from "node:assert/strict";
import { execFile, spawn, spawnSync } from "node:child_process";
import { once } from "node:events";
import fs from "node:fs/promises";
import { createRequire } from "node:module";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import { promisify } from "node:util";
import zlib from "node:zlib";

import {
  BUNDLE,
  TARGETS,
  goBuild,
  goEnv,
  platformManifest,
  rootManifest,
  stage,
  targetKey,
} from "./package.mjs";

const run = promisify(execFile);
const repo = path.resolve(import.meta.dirname, "..");
const launcherPath = path.join(repo, "bin", "agent-minecraft.cjs");
const launcher = createRequire(import.meta.url)(launcherPath);
const hostKey = `${process.platform}-${process.arch}`;
const hostSupported = launcher.SUPPORTED.includes(hostKey);
const VERSION = "0.2.0";

const source = {
  name: "agent-minecraft",
  version: VERSION,
  private: true,
  description: "Control real Minecraft Java Edition clients from a terminal.",
  license: "UNLICENSED",
  bin: { "agent-minecraft": "bin/agent-minecraft.cjs" },
  scripts: {
    test: "node --test scripts/package.test.mjs",
    postinstall: "echo nope",
  },
  devDependencies: { example: "1.0.0" },
  minecraft: {
    version: "26.4",
    sha1: "bd4b52d05a8ff49bef228d21b9ea5f60fda1d70a",
    java: 25,
  },
};

const tempDir = async (t) => {
  const dir = await fs.mkdtemp(
    path.join(os.tmpdir(), "agent-minecraft-package-")
  );
  t.after(() => fs.rm(dir, { recursive: true, force: true }));
  return fs.realpath(dir);
};

const write = async (file, content, mode = 0o644) => {
  await fs.mkdir(path.dirname(file), { recursive: true });
  await fs.writeFile(file, content);
  await fs.chmod(file, mode);
};

// Minimal tar reader for gzipped npm tarballs: returns {path: {mode, data}}.
const readTarball = async (file) => {
  const tar = zlib.gunzipSync(await fs.readFile(file));
  const entries = {};
  for (let offset = 0; offset + 512 <= tar.length;) {
    const header = tar.subarray(offset, offset + 512);
    if (header.every((b) => b === 0)) {
      break;
    }
    const field = (start, length) =>
      header
        .subarray(start, start + length)
        .toString("utf-8")
        .replace(/\0.*$/su, "");
    const prefix = field(345, 155);
    const name = (prefix ? `${prefix}/` : "") + field(0, 100);
    const size = Number.parseInt(field(124, 12).trim() || "0", 8);
    const mode = Number.parseInt(field(100, 8).trim(), 8);
    const type = field(156, 1);
    const data = tar.subarray(offset + 512, offset + 512 + size);
    if (type === "0" || type === "") {
      // oxlint-disable-next-line no-bitwise -- keeps the permission bits
      entries[name] = { mode: mode & 0o777, data };
    }
    offset += 512 + Math.ceil(size / 512) * 512;
  }
  return entries;
};

// A checkout as installDist leaves it, with fake native builds.
const fixtureRoot = async (t) => {
  const root = await tempDir(t);
  await write(path.join(root, "package.json"), JSON.stringify(source, null, 2));
  await write(path.join(root, "README.md"), "# agent-minecraft\n");
  await fs.mkdir(path.join(root, "bin"));
  await fs.copyFile(
    launcherPath,
    path.join(root, "bin", "agent-minecraft.cjs")
  );
  await write(
    path.join(root, "skills", "agent-minecraft", "SKILL.md"),
    "# Skill\n",
    0o600
  );
  await write(
    path.join(root, "skills", "agent-minecraft", "agents", "openai.yaml"),
    "name: agent-minecraft\n"
  );
  await write(
    path.join(root, "skills", "agent-minecraft", ".DS_Store"),
    "junk"
  );
  await write(path.join(root, "docs", "releases.md"), "# Release\n");
  // Source files and bundled components that must never ship in an npm package.
  await write(
    path.join(root, "cli", "go.mod"),
    "module example.com/fixture\n\ngo 1.22\n"
  );
  await write(
    path.join(root, "cli", "cmd", "agent-minecraft", "main.go"),
    "package main\n"
  );
  await write(
    path.join(root, "cli", "internal", "bundle", "package.json"),
    JSON.stringify(source)
  );
  await write(
    path.join(root, "cli", "internal", "bundle", "agent-minecraft-mod.jar"),
    "mod"
  );
  await write(
    path.join(root, "cli", "internal", "bundle", "preview.jar"),
    "preview"
  );
  await write(
    path.join(root, "java", "mod", "src", "main", "java", "Mod.java"),
    "class Mod {}\n"
  );
  return root;
};

// Writes a POSIX script that reports its target, standing in for go build.
const fakeBuild = async ({ target, output }) => {
  await write(
    output,
    `#!/bin/sh\necho "native ${targetKey(target)} $*"\n`,
    0o700
  );
};

const hasGo = spawnSync("go", ["version"]).status === 0;

test("root manifest is publishable and pins platform packages exactly", () => {
  const manifest = rootManifest(source);
  assert.equal(manifest.name, "agent-minecraft");
  assert.equal(manifest.version, VERSION);
  assert.equal(manifest.private, undefined);
  assert.equal(manifest.scripts, undefined);
  assert.equal(manifest.devDependencies, undefined);
  assert.equal(manifest.dependencies, undefined);
  assert.deepEqual(manifest.bin, {
    "agent-minecraft": "bin/agent-minecraft.cjs",
  });
  assert.deepEqual(manifest.optionalDependencies, {
    "@agent-minecraft/darwin-arm64": VERSION,
    "@agent-minecraft/darwin-x64": VERSION,
    "@agent-minecraft/linux-x64": VERSION,
  });
  assert.equal(manifest.license, "UNLICENSED");
  assert.deepEqual(manifest.minecraft, source.minecraft);
});

test("source manifest is validated", () => {
  assert.throws(
    () => rootManifest({ ...source, name: "other" }),
    /name must be agent-minecraft/u
  );
  assert.throws(
    () => rootManifest({ ...source, version: "^0.2.0" }),
    /exact semver/u
  );
  assert.throws(
    () => rootManifest({ ...source, bin: { other: "x.js" } }),
    /bin must map/u
  );
  assert.throws(
    () => rootManifest({ ...source, minecraft: undefined }),
    /minecraft\.version/u
  );
  assert.throws(
    () => rootManifest({ ...source, dependencies: { a: "1" } }),
    /dependencies must be empty/u
  );
  assert.doesNotThrow(() => rootManifest({ ...source, dependencies: {} }));
});

test("platform manifests restrict os and cpu and ship only the executable", () => {
  const seen = new Set();
  for (const target of TARGETS) {
    const manifest = platformManifest(source, target);
    assert.equal(manifest.name, `@agent-minecraft/${target.os}-${target.cpu}`);
    assert.equal(manifest.version, VERSION);
    assert.deepEqual(manifest.os, [target.os]);
    assert.deepEqual(manifest.cpu, [target.cpu]);
    assert.deepEqual(manifest.files, ["bin/agent-minecraft"]);
    assert.equal(manifest.bin, undefined);
    assert.equal(manifest.scripts, undefined);
    assert.deepEqual(manifest.minecraft, source.minecraft);
    seen.add(manifest.name);
  }
  assert.equal(seen.size, 3);
  assert.deepEqual(TARGETS.map(targetKey), launcher.SUPPORTED);
});

test("go environment is pinned per target", () => {
  const env = goEnv(TARGETS[1], {
    PATH: "/bin",
    GOFLAGS: "-race",
    GOAMD64: "v3",
    GOEXPERIMENT: "x",
    GOWORK: "/w",
  });
  assert.equal(env.PATH, "/bin");
  assert.equal(env.CGO_ENABLED, "0");
  assert.equal(env.GOOS, "darwin");
  assert.equal(env.GOARCH, "amd64");
  assert.equal(env.GOAMD64, "v1");
  assert.equal(env.GOWORK, "off");
  assert.equal(env.GOENV, "off");
  assert.equal(env.GOFLAGS, undefined);
  assert.equal(env.GOEXPERIMENT, undefined);
  assert.equal(goEnv(TARGETS[0], {}).GOARM64, "v8.0");
});

for (const name of BUNDLE) {
  test(`stage fails clearly without the bundled ${name}`, async (t) => {
    const root = await fixtureRoot(t);
    await fs.rm(path.join(root, "cli", "internal", "bundle", name));
    await assert.rejects(
      stage({ root, build: fakeBuild }),
      new RegExp(
        `cli/internal/bundle/${name.replace(".", "\\.")} is missing. Run \\./gradlew test installDist`,
        "u"
      )
    );
  });
}

test("stage rejects a stale embedded package.json", async (t) => {
  const root = await fixtureRoot(t);
  await write(
    path.join(root, "cli", "internal", "bundle", "package.json"),
    JSON.stringify({ ...source, version: "0.1.0" })
  );
  await assert.rejects(stage({ root, build: fakeBuild }), /is stale/u);
});

test("stage builds the checkout cli module directly for every target", async (t) => {
  const root = await fixtureRoot(t);
  const builds = [];
  await stage({
    root,
    build: async (options) => {
      builds.push(options);
      await fakeBuild(options);
    },
  });
  assert.deepEqual(
    builds.map((b) => b.cli),
    TARGETS.map(() => path.join(root, "cli"))
  );
  assert.deepEqual(
    builds.map((b) => b.target),
    TARGETS
  );
  const built = await fs.readdir(path.join(root, "build"));
  assert.ok(!built.includes("cli"), "nothing is staged in build/cli");
});

test("stage writes binaries, checksums and repeatable tarballs", async (t) => {
  const root = await fixtureRoot(t);
  const first = await stage({ root, build: fakeBuild });
  const release = path.join(root, "build", "release");

  const binNames = await fs.readdir(path.join(release, "bin"));
  const bins = binNames.toSorted();
  assert.deepEqual(bins, [
    "SHA256SUMS",
    "agent-minecraft-darwin-arm64",
    "agent-minecraft-darwin-x64",
    "agent-minecraft-linux-x64",
  ]);
  for (const bin of bins.slice(1)) {
    const { mode } = await fs.stat(path.join(release, "bin", bin));
    // oxlint-disable-next-line no-bitwise -- keeps the permission bits
    assert.equal(mode & 0o777, 0o755);
  }
  const sums = await fs.readFile(
    path.join(release, "bin", "SHA256SUMS"),
    "utf-8"
  );
  const lines = sums.trim().split("\n");
  assert.equal(lines.length, 3);
  for (const binary of first.binaries) {
    assert.ok(
      lines.includes(`${binary.sha256}  ${path.basename(binary.file)}`)
    );
  }
  if (spawnSync("shasum", ["--version"]).status === 0) {
    const check = spawnSync("shasum", ["-a", "256", "-c", "SHA256SUMS"], {
      cwd: path.join(release, "bin"),
    });
    assert.equal(check.status, 0, check.stdout.toString());
  }

  const tarballs = await fs.readdir(path.join(release, "npm"));
  assert.deepEqual(tarballs.toSorted(), [
    "agent-minecraft-darwin-arm64.tgz",
    "agent-minecraft-darwin-x64.tgz",
    "agent-minecraft-linux-x64.tgz",
    "agent-minecraft.tgz",
  ]);

  const rootTar = await readTarball(
    path.join(release, "npm", "agent-minecraft.tgz")
  );
  assert.deepEqual(Object.keys(rootTar).toSorted(), [
    "package/README.md",
    "package/bin/agent-minecraft.cjs",
    "package/package.json",
    "package/skills/agent-minecraft/SKILL.md",
    "package/skills/agent-minecraft/agents/openai.yaml",
  ]);
  assert.equal(rootTar["package/bin/agent-minecraft.cjs"].mode, 0o755);
  assert.equal(rootTar["package/skills/agent-minecraft/SKILL.md"].mode, 0o644);
  const packed = JSON.parse(rootTar["package/package.json"].data);
  assert.deepEqual(packed, rootManifest(source));
  assert.equal(packed.scripts, undefined);

  for (const target of TARGETS) {
    const key = targetKey(target);
    const tar = await readTarball(
      path.join(release, "npm", `agent-minecraft-${key}.tgz`)
    );
    assert.deepEqual(Object.keys(tar).toSorted(), [
      "package/bin/agent-minecraft",
      "package/package.json",
    ]);
    assert.equal(tar["package/bin/agent-minecraft"].mode, 0o755);
    assert.match(
      tar["package/bin/agent-minecraft"].data.toString(),
      new RegExp(`native ${key}`, "u")
    );
    assert.deepEqual(
      JSON.parse(tar["package/package.json"].data),
      platformManifest(source, target)
    );
  }

  // A second run from a fresh checkout path reproduces every byte.
  const other = await fixtureRoot(t);
  const second = await stage({ root: other, build: fakeBuild });
  assert.deepEqual(
    second.packages.map((p) => p.integrity),
    first.packages.map((p) => p.integrity)
  );
  for (const pkg of first.packages) {
    const twin = path.join(
      other,
      "build",
      "release",
      "npm",
      path.basename(pkg.file)
    );
    assert.deepEqual(
      await fs.readFile(twin),
      await fs.readFile(pkg.file),
      path.basename(pkg.file)
    );
  }
  assert.equal(
    await fs.readFile(
      path.join(other, "build", "release", "bin", "SHA256SUMS"),
      "utf-8"
    ),
    sums
  );
});

test("skills are required", async (t) => {
  const root = await fixtureRoot(t);
  await fs.rm(path.join(root, "skills"), { recursive: true });
  await assert.rejects(stage({ root, build: fakeBuild }), /skills is missing/u);
});

test(
  "npm installs the staged tarballs without scripts and runs the launcher",
  { skip: !hostSupported && "unsupported host" },
  async (t) => {
    const root = await fixtureRoot(t);
    await stage({ root, build: fakeBuild });
    const npmDir = path.join(root, "build", "release", "npm");
    const prefix = await tempDir(t);
    const cache = await tempDir(t);
    // Other platforms' optional packages cannot be fetched offline and are skipped.
    await run(
      "npm",
      [
        "install",
        "--global",
        "--prefix",
        prefix,
        "--ignore-scripts",
        "--offline",
        "--no-audit",
        "--no-fund",
        "--cache",
        cache,
        path.join(npmDir, "agent-minecraft.tgz"),
        path.join(npmDir, `agent-minecraft-${hostKey}.tgz`),
      ],
      { env: { ...process.env, npm_config_registry: "http://127.0.0.1:9/" } }
    );
    const bin = path.join(prefix, "bin", "agent-minecraft");
    const { stdout } = await run(bin, ["--version", "two words"]);
    assert.equal(stdout, `native ${hostKey} --version two words\n`);
  }
);

// An installed layout with a fake native binary for the host platform.
const installed = async (
  t,
  script,
  { version = VERSION, withPlatform = true } = {}
) => {
  const dir = await tempDir(t);
  const pkg = path.join(dir, "node_modules", "agent-minecraft");
  await write(
    path.join(pkg, "package.json"),
    JSON.stringify({ name: "agent-minecraft", version })
  );
  await fs.mkdir(path.join(pkg, "bin"), { recursive: true });
  await fs.copyFile(launcherPath, path.join(pkg, "bin", "agent-minecraft.cjs"));
  if (withPlatform) {
    const native = path.join(dir, "node_modules", "@agent-minecraft", hostKey);
    await write(
      path.join(native, "package.json"),
      JSON.stringify({ name: `@agent-minecraft/${hostKey}`, version: VERSION })
    );
    await write(
      path.join(native, "bin", "agent-minecraft"),
      `#!/bin/sh\n${script}\n`,
      0o755
    );
  }
  return path.join(pkg, "bin", "agent-minecraft.cjs");
};

const node = async (args, options = {}) => {
  const child = spawn(process.execPath, args, {
    stdio: ["ignore", "pipe", "pipe"],
    ...options,
  });
  let stdout = "";
  let stderr = "";
  child.stdout.on("data", (d) => {
    stdout += d;
  });
  child.stderr.on("data", (d) => {
    stderr += d;
  });
  options.onSpawn?.(child, () => stdout);
  const [code, signal] = await once(child, "close");
  return { code, signal, stdout, stderr };
};

test("launcher rejects unsupported platforms", () => {
  assert.throws(
    () => launcher.resolveBinary({ platform: "win32", arch: "x64" }),
    /does not provide a native CLI for win32 x64.\nSupported platforms: darwin-arm64, darwin-x64, linux-x64/u
  );
  assert.throws(
    () => launcher.resolveBinary({ platform: "linux", arch: "ia32" }),
    launcher.LaunchError
  );
});

const hostOnly = { skip: !hostSupported && "unsupported host" };

test("launcher explains a missing platform package", hostOnly, async (t) => {
  const cjs = await installed(t, "exit 0", { withPlatform: false });
  const result = await node([cjs, "--version"]);
  assert.equal(result.code, 1);
  assert.equal(result.stdout, "");
  assert.match(
    result.stderr,
    new RegExp(
      `could not find its native CLI package @agent-minecraft/${hostKey}@${VERSION}`,
      "u"
    )
  );
  assert.match(result.stderr, /--omit=optional/u);
  assert.match(result.stderr, /npm install --global agent-minecraft@0\.2\.0/u);
});

test(
  "launcher rejects a platform package with another version",
  hostOnly,
  async (t) => {
    const cjs = await installed(t, "exit 0", { version: "0.3.0" });
    const result = await node([cjs]);
    assert.equal(result.code, 1);
    assert.match(
      result.stderr,
      /agent-minecraft 0\.3\.0 found @agent-minecraft\/.*@0\.2\.0/u
    );
  }
);

test(
  "launcher passes arguments, stdio and exit status through",
  hostOnly,
  async (t) => {
    const cjs = await installed(
      t,
      'printf "%s|" "$@"; echo; echo err >&2; read line; echo "in:$line"; exit 7'
    );
    const child = spawn(process.execPath, [cjs, "a b", "", "--x=1"], {
      stdio: ["pipe", "pipe", "pipe"],
    });
    child.stdin.end("hello\n");
    let stdout = "";
    let stderr = "";
    child.stdout.on("data", (d) => {
      stdout += d;
    });
    child.stderr.on("data", (d) => {
      stderr += d;
    });
    const [code] = await once(child, "close");
    assert.equal(code, 7);
    assert.equal(stdout, "a b||--x=1|\nin:hello\n");
    assert.equal(stderr, "err\n");
  }
);

test("launcher reports death by signal", hostOnly, async (t) => {
  const cjs = await installed(t, "kill -TERM $$");
  const result = await node([cjs]);
  assert.equal(result.code, null);
  assert.equal(result.signal, "SIGTERM");
});

// Exercise both the execve path and the child-process fallback.
for (const mode of ["execve", "spawn"]) {
  test(
    `launcher delivers signals to the native CLI (${mode})`,
    hostOnly,
    async (t) => {
      const cjs = await installed(
        t,
        "trap 'echo \"got TERM\"; exit 3' TERM; echo ready; while :; do sleep 0.05; done"
      );
      const args =
        mode === "execve"
          ? [cjs]
          : [
              "-e",
              "process.execve = undefined; require(process.argv[1]).main()",
              cjs,
            ];
      const result = await node(args, {
        onSpawn(child, out) {
          const timer = setInterval(() => {
            if (out().includes("ready")) {
              clearInterval(timer);
              child.kill("SIGTERM");
            }
          }, 20);
          child.on("close", () => clearInterval(timer));
        },
      });
      assert.equal(result.stdout, "ready\ngot TERM\n");
      assert.equal(result.code, 3);
    }
  );

  test(`launcher mirrors an uncaught signal (${mode})`, hostOnly, async (t) => {
    const cjs = await installed(t, "kill -HUP $$");
    const args =
      mode === "execve"
        ? [cjs]
        : [
            "-e",
            "process.execve = undefined; require(process.argv[1]).main()",
            cjs,
          ];
    const result = await node(args);
    assert.equal(result.signal, "SIGHUP");
  });
}

// A module shaped like cli/: the embedded tag must reach internal packages,
// which embed files beside their sources.
test(
  "real go cross-compiles every target with the embedded tag",
  { skip: !hasGo && "go unavailable" },
  async (t) => {
    const cli = await tempDir(t);
    await write(
      path.join(cli, "go.mod"),
      "module example.com/fixture\n\ngo 1.22\n"
    );
    await write(
      path.join(cli, "cmd", "agent-minecraft", "main.go"),
      'package main\n\nimport ("fmt"; "os"; "runtime"; "example.com/fixture/internal/bundle")\n\nfunc main() { fmt.Println(string(bundle.Data), runtime.GOOS, runtime.GOARCH, len(os.Args)-1) }\n'
    );
    await write(
      path.join(cli, "internal", "bundle", "embedded.go"),
      '//go:build embedded\n\npackage bundle\n\nimport _ "embed"\n\n//go:embed data.txt\nvar Data []byte\n'
    );
    await write(
      path.join(cli, "internal", "bundle", "fallback.go"),
      '//go:build !embedded\n\npackage bundle\n\nvar Data = []byte("plain")\n'
    );
    await write(path.join(cli, "internal", "bundle", "data.txt"), "embedded");
    const out = await tempDir(t);
    for (const target of TARGETS) {
      const output = path.join(out, targetKey(target));
      await goBuild({ cli, target, output });
      const binary = await fs.readFile(output);
      const magic = target.os === "linux" ? "7f454c46" : "cffaedfe";
      assert.equal(
        binary.subarray(0, 4).toString("hex"),
        magic,
        targetKey(target)
      );
      assert.ok(!binary.includes(Buffer.from(cli)), "paths are trimmed");
      if (targetKey(target) === hostKey) {
        const { stdout } = await run(output, ["x"]);
        assert.equal(stdout, `embedded ${target.goos} ${target.goarch} 1\n`);
      }
    }
    // Rebuilding reproduces the same bytes.
    const again = path.join(out, "again");
    await goBuild({ cli, target: TARGETS[2], output: again });
    assert.deepEqual(
      await fs.readFile(again),
      await fs.readFile(path.join(out, targetKey(TARGETS[2])))
    );
  }
);

// The real module, without ignored files and with stand-in components, builds for every target.
test(
  "the repository cli module cross-compiles with a bundle",
  { skip: !hasGo && "go unavailable" },
  async (t) => {
    const cli = path.join(await tempDir(t), "cli");
    const tracked = spawnSync(
      "git",
      ["ls-files", "-z", "--cached", "--others", "--exclude-standard", "cli"],
      {
        cwd: repo,
        encoding: "utf-8",
      }
    );
    assert.equal(tracked.status, 0, tracked.stderr);
    for (const file of tracked.stdout.split("\0").filter(Boolean)) {
      await write(
        path.join(cli, path.relative("cli", file)),
        await fs.readFile(path.join(repo, file))
      );
    }
    const pins = await fs.readFile(path.join(repo, "package.json"));
    const bundle = path.join(cli, "internal", "bundle");
    await write(path.join(bundle, "package.json"), pins);
    await write(path.join(bundle, "agent-minecraft-mod.jar"), "mod");
    await write(path.join(bundle, "preview.jar"), "preview");
    const out = await tempDir(t);
    for (const target of TARGETS) {
      const output = path.join(out, targetKey(target));
      await goBuild({ cli, target, output });
      if (targetKey(target) === hostKey) {
        const home = await tempDir(t);
        const { stdout } = await run(output, ["--version"], {
          env: { ...process.env, AGENT_MINECRAFT_HOME: home },
        });
        assert.equal(JSON.parse(stdout).version, JSON.parse(pins).version);
      }
    }
  }
);
