#!/usr/bin/env node
"use strict";

// Runs the native agent-minecraft CLI from the platform package that npm
// installed as an optional dependency. Uses only the Node standard library and
// needs no install scripts, so `npm install --ignore-scripts` and `npx` work.

const { spawn } = require("node:child_process");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const { isMainThread } = require("node:worker_threads");

const SUPPORTED = ["darwin-arm64", "darwin-x64", "linux-x64"];

const platformKey = (platform = process.platform, arch = process.arch) =>
  `${platform}-${arch}`;

const platformPackage = (key) => `@agent-minecraft/${key}`;

const readVersion = () => {
  try {
    return JSON.parse(
      fs.readFileSync(path.join(__dirname, "..", "package.json"), "utf-8")
    ).version;
  } catch {
    // Without a readable package.json there is no version to check.
  }
};

class LaunchError extends Error {
  constructor(message) {
    super(message);
    this.name = "LaunchError";
  }
}

const resolveBinary = ({
  platform = process.platform,
  arch = process.arch,
  paths,
} = {}) => {
  const key = platformKey(platform, arch);
  if (!SUPPORTED.includes(key)) {
    throw new LaunchError(
      `agent-minecraft does not provide a native CLI for ${platform} ${arch}.\n` +
        `Supported platforms: ${SUPPORTED.join(", ")}.`
    );
  }
  const name = platformPackage(key);
  const version = readVersion();
  let manifest;
  try {
    manifest = require.resolve(
      `${name}/package.json`,
      paths ? { paths } : undefined
    );
  } catch {
    const spec = version ? `agent-minecraft@${version}` : "agent-minecraft";
    throw new LaunchError(
      `agent-minecraft could not find its native CLI package ${name}${version ? `@${version}` : ""}.\n` +
        `npm installs it as an optional dependency for ${key}. It is missing when optional\n` +
        `dependencies were omitted (--omit=optional, --no-optional or a lockfile created on\n` +
        `another platform). Reinstall with optional dependencies, for example:\n` +
        `  npm install --global ${spec}\n` +
        `  npx ${spec} --version`
    );
  }
  const dir = path.dirname(manifest);
  let installed;
  try {
    installed = JSON.parse(fs.readFileSync(manifest, "utf-8")).version;
  } catch {
    installed = undefined;
  }
  if (version && installed !== version) {
    throw new LaunchError(
      `agent-minecraft ${version} found ${name}@${installed ?? "unknown"} at ${dir}.\n` +
        `Both packages must have the same version. Reinstall agent-minecraft@${version}.`
    );
  }
  const binary = path.join(dir, "bin", "agent-minecraft");
  try {
    fs.accessSync(binary, fs.constants.X_OK);
  } catch {
    throw new LaunchError(
      `agent-minecraft found ${name} but ${binary} is missing or not executable.`
    );
  }
  return binary;
};

// Replace this process where possible, so the native CLI receives signals and
// reports its exit status directly. Otherwise run it as a child, forward
// signals and mirror its exit.
const run = (binary, args) => {
  if (typeof process.execve === "function" && isMainThread) {
    try {
      process.execve(binary, [binary, ...args], process.env);
    } catch {
      // Fall through to a child process, e.g. when execve is unavailable.
    }
  }
  const child = spawn(binary, args, { stdio: "inherit" });
  const forwarded = [
    "SIGINT",
    "SIGTERM",
    "SIGHUP",
    "SIGQUIT",
    "SIGUSR1",
    "SIGUSR2",
  ];
  const handlers = new Map();
  for (const signal of forwarded) {
    const handler = () => {
      try {
        child.kill(signal);
      } catch {
        // The child already exited.
      }
    };
    handlers.set(signal, handler);
    process.on(signal, handler);
  }
  child.on("error", (error) => {
    process.stderr.write(
      `agent-minecraft: could not start ${binary}: ${error.message}\n`
    );
    process.exit(1);
  });
  child.on("exit", (code, signal) => {
    for (const [name, handler] of handlers) {
      process.removeListener(name, handler);
    }
    if (signal) {
      // Die from the same signal so callers see the real termination reason.
      try {
        process.kill(process.pid, signal);
      } catch {
        // Fall back to the shell convention below.
      }
      process.exit(128 + (os.constants.signals[signal] ?? 0));
    }
    process.exit(code ?? 1);
  });
};

const main = () => {
  let binary;
  try {
    binary = resolveBinary();
  } catch (error) {
    if (!(error instanceof LaunchError)) {
      throw error;
    }
    process.stderr.write(`${error.message}\n`);
    process.exit(1);
  }
  run(binary, process.argv.slice(2));
};

if (require.main === module) {
  main();
}

module.exports = {
  SUPPORTED,
  platformKey,
  platformPackage,
  resolveBinary,
  run,
  main,
  LaunchError,
};
