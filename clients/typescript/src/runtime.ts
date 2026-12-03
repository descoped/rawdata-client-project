/**
 * Where the bridge's runtime is: given, in `RAWDATA_BRIDGE_RUNTIME`, or in this platform's runtime package
 * (`@descoped/rawdata-client-runtime-<platform>`, an optional dependency npm installs for the platform it runs on).
 */

import { existsSync } from "node:fs";
import { createRequire } from "node:module";
import { dirname, join } from "node:path";

import { RuntimeNotFoundError } from "./errors.js";

export const RUNTIME_ENV = "RAWDATA_BRIDGE_RUNTIME";
export const LAUNCHER = join("bridge", "rawdata-bridge.jar");

export function java(runtime: string): string {
  return join(runtime, "bin", process.platform === "win32" ? "java.exe" : "java");
}

export function check(runtime: string): string {
  if (existsSync(java(runtime)) && existsSync(join(runtime, LAUNCHER))) {
    return runtime;
  }
  throw new RuntimeNotFoundError(
    `${runtime} is no bridge runtime: it has no bin/java and bridge/rawdata-bridge.jar ` +
      "(make one with: java -jar rawdata-bridge-<version>.jar build-runtime)",
  );
}

/** The name of this platform's runtime package. */
export function runtimePackage(): string {
  return `@descoped/rawdata-client-runtime-${process.platform}-${process.arch}`;
}

/** The runtime to use: the one given, `RAWDATA_BRIDGE_RUNTIME`, or the one of this platform's runtime package. */
export function locate(given?: string): string {
  if (given !== undefined) {
    return check(given);
  }
  const configured = process.env[RUNTIME_ENV];
  if (configured) {
    return check(configured);
  }
  const name = runtimePackage();
  let manifest: string;
  try {
    manifest = createRequire(import.meta.url).resolve(`${name}/package.json`);
  } catch {
    throw new RuntimeNotFoundError(
      `No bridge runtime: the package ${name} is not installed (there is one for linux-x64, linux-arm64, ` +
        `darwin-arm64 and win32-x64); set ${RUNTIME_ENV} to a runtime made with build-runtime`,
    );
  }
  return check(join(dirname(manifest), "runtime"));
}
