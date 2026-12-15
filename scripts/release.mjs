import { createHash } from "node:crypto";
import { existsSync } from "node:fs";
import { copyFile, mkdir, mkdtemp, opendir, readFile, rm, writeFile } from "node:fs/promises";
import { homedir, tmpdir } from "node:os";
import { basename, dirname, join, relative, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { spawnSync } from "node:child_process";
import { publicFiles } from "./public-source.mjs";

const root = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const properties = await readFile(join(root, "gradle.properties"), "utf8");
const version = /^version=(.+)$/mu.exec(properties)?.[1]?.trim();
if (!version) throw new Error("gradle.properties 缺少 version");
const releaseRoot = join(root, "release");
const tempRoot = await mkdtemp(join(tmpdir(), "rwmod-simulator-release-"));
const windowsNativeRuntime = (await readFile(join(root, "native", "windows-x64-runtime.txt"), "utf8"))
  .split(/\r?\n/u)
  .map((line) => line.trim())
  .filter((line) => line.length > 0 && !line.startsWith("#"))
  .map((line) => line.slice(line.indexOf(":") + 1));

function run(command, args, options = {}) {
  const result = spawnSync(command, args, {
    cwd: options.cwd ?? root,
    env: { ...process.env, ...options.env },
    encoding: options.encoding ?? "utf8",
    maxBuffer: 64 * 1024 * 1024,
    windowsHide: true,
    shell: options.shell ?? false,
  });
  if (result.error !== undefined) throw result.error;
  if (result.status !== 0) throw new Error(`${command} ${args.join(" ")} 失败：${result.stderr || result.stdout}`);
  return result.stdout;
}

async function filesUnder(directory) {
  if (!existsSync(directory)) return [];
  const result = [];
  const handle = await opendir(directory);
  for await (const entry of handle) {
    const path = join(directory, entry.name);
    if (entry.isDirectory()) result.push(...await filesUnder(path));
    else if (entry.isFile()) result.push(path);
  }
  return result;
}

async function sourcePackage() {
  const stage = join(tempRoot, "source", "rwmod-simulator");
  await mkdir(stage, { recursive: true });
  for (const path of await publicFiles()) {
    const destination = join(stage, path);
    await mkdir(dirname(destination), { recursive: true });
    await copyFile(join(root, path), destination);
  }
  await writeFile(join(stage, "PACKAGE-README.md"), `# rwmod-simulator ${version} 公开源码包\n\n本包提供引擎、模拟器、原生桥源码和构建脚本。运行资源与依赖的取得方式见 README。使用已构建的 Windows x64 桌面包可直接连接工具包。\n`, "utf8");
  const artifact = join(releaseRoot, `rwmod-simulator-${version}-source.zip`);
  await rm(artifact, { force: true });
  run("tar", ["-a", "-cf", artifact, "-C", join(tempRoot, "source"), "rwmod-simulator"]);
  return artifact;
}

function sha256(bytes) {
  return createHash("sha256").update(bytes).digest("hex");
}

async function rejectMachinePaths(directory) {
  const candidates = [root, dirname(root), homedir(), process.env.USERPROFILE]
    .filter((value) => typeof value === "string" && value.length > 3);
  for (const path of await filesUnder(directory)) {
    const text = (await readFile(path)).toString("latin1").toLocaleLowerCase("en");
    for (const candidate of candidates) {
      if (text.includes(candidate.toLocaleLowerCase("en"))
        || text.includes(candidate.replaceAll("\\", "/").toLocaleLowerCase("en"))) {
        throw new Error(`发布包包含本机路径：${relative(directory, path)}`);
      }
    }
  }
}

try {
  await mkdir(releaseRoot, { recursive: true });
  const sourceArtifact = await sourcePackage();
  if (process.env.RWMOD_SKIP_NATIVE_BUILD === "1") {
    throw new Error("正式发布不能跳过 GUI native 构建；本地开发请直接运行 Gradle 任务");
  }
  const protocolOutput = String(run("gradlew.bat", [
    ":desktop:simulatorProtocolSelfCheck", "--no-daemon", "--console=plain",
  ], { shell: true }));
  const protocolLine = protocolOutput.split(/\r?\n/u).find((line) => line.startsWith("{\"ok\":"));
  if (protocolLine === undefined) throw new Error("协议自检未返回 JSON 结果");
  const protocol = JSON.parse(protocolLine);
  if (protocol.ok !== true || typeof protocol.protocolVersion !== "string"
      || !/^[a-f0-9]{64}$/u.test(protocol.schemaHash ?? "")) {
    throw new Error("协议自检结果无效");
  }
  const prebuiltName = `rwmod-simulator-${version}-windows-x64-desktop.zip`;
  const built = join(root, "desktop", "build", "distributions", prebuiltName);
  const reusePrebuilt = process.env.RWMOD_USE_EXISTING_DESKTOP === "1";
  if (!reusePrebuilt) {
    // 完整自检需要游戏运行资源和原生依赖。
    run("gradlew.bat", [
      ":desktop:simulatorNativeLoadSelfCheck", ":desktop:simulatorSelfCheck",
      ":desktop:simulatorEventStreamSelfCheck", ":desktop:simulatorUnsafeAccessSelfCheck",
      ":desktop:packageDesktopDistribution", "--no-daemon",
    ], { shell: true });
  }
  if (!existsSync(built)) throw new Error(`缺少预构建包：${built}`);
  const prebuiltArtifact = join(releaseRoot, prebuiltName);
  await copyFile(built, prebuiltArtifact);
  const tempCheck = join(tempRoot, "prebuilt-check");
  await mkdir(tempCheck, { recursive: true });
  run("tar", ["-xf", prebuiltArtifact, "-C", tempCheck]);
  await rejectMachinePaths(tempCheck);
  for (const required of [
    "rwmod-simulator/rwmod-simulator.exe",
    ...windowsNativeRuntime.map((name) => `rwmod-simulator/app/natives/${name}`),
  ]) {
    if (!existsSync(join(tempCheck, required))) throw new Error(`GUI 发布包缺少 ${required}`);
  }
  const files = [];
  for (const [path, role, mediaType, platform] of [
    [sourceArtifact, "source-audit", "application/zip", "source"],
    [prebuiltArtifact, "windows-x64-desktop", "application/zip", "windows-x64"],
  ]) {
    const bytes = await readFile(path);
    files.push({ role, artifact: basename(path), mediaType, platform, bytes: bytes.length, sha256: sha256(bytes) });
  }
  const commit = String(run("git", ["rev-parse", "HEAD"])).trim();
  const dirty = String(run("git", ["status", "--porcelain=v1"])).trim().length > 0;
  const manifest = {
    schemaVersion: "1.0.0",
    name: "rwmod-simulator",
    version,
    archiveRoot: "rwmod-simulator",
    entrypoints: { home: ".", executable: "rwmod-simulator.exe" },
    commit,
    dirty,
    nativeBuildSkipped: false,
    nativeBuild: { rebuiltThisRun: !reusePrebuilt, verifiedInArtifact: true, loadSelfCheck: true },
    capabilities: ["headless", "gui", "typed-jsonl", "protocol-self-check"],
    protocol: {
      version: protocol.protocolVersion,
      schemaHash: protocol.schemaHash,
      maxFrameBytes: protocol.maxFrameBytes,
      selfCheck: true,
    },
    artifacts: files,
    prebuiltInstall: "解压 desktop ZIP 后，将包含 rwmod-simulator.exe 的目录传给 rwmod sim link。",
  };
  await writeFile(join(releaseRoot, "release.json"), `${JSON.stringify(manifest, null, 2)}\n`, "utf8");
  await writeFile(join(releaseRoot, "SHA256SUMS.txt"), `${files.map((item) => `${item.sha256}  ${item.artifact}`).join("\n")}\n`, "ascii");
  process.stdout.write(`${JSON.stringify(manifest, null, 2)}\n`);
} finally {
  await rm(tempRoot, { recursive: true, force: true, maxRetries: 3 });
}
