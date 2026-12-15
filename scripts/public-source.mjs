import { execFileSync } from "node:child_process";
import { lstat, readdir, realpath } from "node:fs/promises";
import { join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const script = fileURLToPath(import.meta.url);
const root = await realpath(fileURLToPath(new URL("../", import.meta.url)));
// 源码包包含完整 Java 和原生桥源码，排除运行素材和本地依赖。
export async function publicFiles() {
  const files = [
    ".gitattributes", ".gitignore", ".github/workflows/deploy.yml", "LICENSE", "README.md",
    "build.gradle.kts", "settings.gradle.kts", "gradle.properties", "gradlew", "gradlew.bat",
    "gradle/libs.versions.toml", "gradle/wrapper/gradle-wrapper.jar", "gradle/wrapper/gradle-wrapper.properties",
    "native/windows-x64-runtime.txt", "desktop/build.gradle.kts",
    "desktop/src/selfCheckMod/mod-info.txt", "desktop/src/selfCheckMod/queue_factory.ini",
    "scripts/public-source.mjs", "scripts/release.mjs",
    "native/rocketConnector/CMakeLists.txt", "native/rocketConnector/FindLibRocket.cmake",
    "native/rocketConnector/src/rocket_connector.cpp",
    ...(await readdir(join(root, "desktop/src/main/java"), { recursive: true }))
      .filter(name => name.endsWith(".java"))
      .map(name => "desktop/src/main/java/" + name.replaceAll("\\", "/")),
  ];
  for (const path of files) {
    const absolute = join(root, path);
    if (!(await lstat(absolute)).isFile() || await realpath(absolute) !== absolute) {
      throw new Error("公开清单只允许原位普通文件：" + path);
    }
  }
  return files.sort();
}

if (process.argv[1] && resolve(process.argv[1]) === script) {
  const files = await publicFiles();
  if (process.argv[2] === "list") {
    process.stdout.write(files.join("\n") + "\n");
  } else if (process.argv[2] === "check") {
    const tracked = execFileSync("git", ["ls-files", "-z"], { cwd: root, encoding: "utf8" }).split("\0").filter(Boolean);
    const allowed = new Set(files);
    if (tracked.length !== allowed.size || tracked.some(path => !allowed.has(path))) {
      throw new Error("Git 跟踪的文件与公开清单不一致，请核查意外加入或缺失的文件");
    }
    console.log("公开源码清单通过，共 " + files.length + " 个文件");
  } else {
    throw new Error("用法：node scripts/public-source.mjs list|check");
  }
}
