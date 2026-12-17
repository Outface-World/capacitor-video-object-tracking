// `npm run test:app -- <capacitor> [--platforms <id>,…] [--keep]`: builds the plugin into a new app.
// It packs the plugin as npm would publish it, makes an app with that Capacitor's own CLI in a
// temporary directory, installs the tarball, runs `cap sync` and builds the app for each platform
// asked for. `<capacitor>` is a major (its newest release) or an exact release: 7, 8, 7.0.0.
// A platform this machine cannot build is skipped with the reason; in CI (`CI` set) that fails.
// See CONTRIBUTING.md.
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const PLUGIN = 'capacitor-video-object-tracking';
const PLATFORMS = ['android', 'ios-spm', 'ios-cocoapods'];
// The oldest Xcode major that builds each Capacitor major.
const XCODE_FOR = { 7: 16, 8: 26 };
const USAGE = `usage: npm run test:app -- <capacitor> [--platforms <id>,…] [--keep]
  <capacitor>  a Capacitor major (its newest release) or an exact release, e.g. 7, 8 or 7.0.0
  --platforms  only these: ${PLATFORMS.join(', ')}
  --keep       leave the temporary app in place and print where it is`;

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const read = (...parts) => fs.readFileSync(path.join(...parts), 'utf8');
const pkg = JSON.parse(read(root, 'package.json'));

function fail(message) {
  console.error(`${message}\n\n${USAGE}`);
  process.exit(2);
}

const args = process.argv.slice(2);
let asked;
let platforms = PLATFORMS;
let keep = false;
for (let i = 0; i < args.length; i++) {
  if (args[i] === '--keep') keep = true;
  else if (args[i] === '--platforms') platforms = (args[++i] ?? '').split(',').filter(Boolean);
  else if (args[i].startsWith('-') || asked) fail(`unexpected argument: ${args[i]}`);
  else asked = args[i];
}
const match = /^(\d+)(\.\d+\.\d+)?$/.exec(asked ?? '');
if (!match) fail('which Capacitor version?');
const unknown = platforms.filter((id) => !PLATFORMS.includes(id));
if (unknown.length || !platforms.length) fail(`no such platform: ${unknown.join(', ') || '(none given)'}`);
const major = Number(match[1]);
const range = /^>=(\d+)\.0\.0 <(\d+)\.0\.0$/.exec(pkg.peerDependencies['@capacitor/core']);
if (!range || major < Number(range[1]) || major >= Number(range[2]))
  fail(`the plugin supports Capacitor ${pkg.peerDependencies['@capacitor/core']}, not ${asked}`);

// The children run in other packages: npm's description of this one is dropped.
const env = Object.fromEntries(
  Object.entries(process.env).filter(
    ([name]) => !/^(npm_(package|lifecycle)_|npm_config_local_prefix$|INIT_CWD$)/.test(name),
  ),
);

// realpath: macOS's temporary directory is behind a symbolic link.
const work = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'plugin-in-app-')));
process.on('exit', () => {
  if (keep) console.log(`kept ${work}`);
  else fs.rmSync(work, { recursive: true, force: true, maxRetries: 3 });
});

function run(cmd, cmdArgs, cwd, name = `${path.basename(cmd)} ${cmdArgs[0]}`) {
  console.log(`$ ${cmd} ${cmdArgs.join(' ')}   (${path.relative(work, cwd) || '.'})`);
  const { status, signal, error } = spawnSync(cmd, cmdArgs, { cwd, env, stdio: 'inherit' });
  if (status !== 0) throw new Error(`${name}: ${error?.message ?? signal ?? `exit ${status}`}`);
}

function output(cmd, cmdArgs, cwd = work) {
  const { status, stdout, stderr } = spawnSync(cmd, cmdArgs, { cwd, env, encoding: 'utf8', maxBuffer: 1 << 26 });
  return status === 0 ? stdout + stderr : undefined;
}

function edit(file, change) {
  fs.writeFileSync(file, change(fs.readFileSync(file, 'utf8')));
}

function expect(file, text) {
  if (!read(file).includes(text)) throw new Error(`${path.relative(work, file)} does not have ${text}`);
}

// What this machine has

function androidMissing() {
  const java = env.JAVA_HOME ? path.join(env.JAVA_HOME, 'bin', 'java') : 'java';
  const jdk = /version "(\d+)/.exec(output(java, ['-version']) ?? '')?.[1];
  if (!jdk || Number(jdk) < 21) return `needs JDK 21 (JAVA_HOME)${jdk ? `, found ${jdk}` : ''}`;
  if (!env.ANDROID_HOME && !env.ANDROID_SDK_ROOT) return 'needs the Android SDK (ANDROID_HOME)';
  return undefined;
}

function iosMissing() {
  if (process.platform !== 'darwin') return 'needs macOS with Xcode';
  const xcode = /^Xcode (\d+)/m.exec(output('xcodebuild', ['-version']) ?? '');
  if (!xcode) return 'needs Xcode';
  if (Number(xcode[1]) < XCODE_FOR[major])
    return `Capacitor ${major} needs Xcode ${XCODE_FOR[major]} or later, found ${xcode[1]}`;
  return undefined;
}

function cocoapodsMissing() {
  return iosMissing() ?? (output('pod', ['--version']) ? undefined : 'needs CocoaPods');
}

// Capacitor 7's CLI refuses `cap add ios` without CocoaPods, whichever package manager is asked for.
function spmMissing() {
  const missing = major < 8 ? cocoapodsMissing() : iosMissing();
  return missing === 'needs CocoaPods' ? `Capacitor ${major}'s CLI needs CocoaPods to add iOS` : missing;
}

// What the platforms share

function newestOf(wanted) {
  const versions = JSON.parse(output('npm', ['view', '@capacitor/core', 'versions', '--json']) ?? '[]');
  const newest = versions
    .map((version) => /^(\d+)\.(\d+)\.(\d+)$/.exec(version))
    .filter((found) => found && Number(found[1]) === wanted)
    .map((found) => [Number(found[2]), Number(found[3])])
    .sort((a, b) => b[0] - a[0] || b[1] - a[1])[0];
  if (!newest) throw new Error(`no release of Capacitor ${wanted} was found on npm`);
  return [wanted, ...newest].join('.');
}

let version;
try {
  version = match[2] ? asked : newestOf(major);
} catch (error) {
  console.error(error.message);
  process.exit(1);
}

let packed;
/** The tarball as npm would publish it, built from a copy of the checkout's own files. */
function tarball() {
  if (packed) return packed;
  const dir = path.join(work, 'source');
  const listed = output('git', ['ls-files', '-z', '--cached', '--others', '--exclude-standard'], root);
  if (listed === undefined) throw new Error('git ls-files failed: this runs in a git checkout');
  for (const file of new Set(listed.split('\0').filter(Boolean))) {
    if (file.startsWith('example-app/')) continue;
    const from = path.join(root, file);
    if (!fs.lstatSync(from, { throwIfNoEntry: false })) continue;
    fs.cpSync(from, path.join(dir, file), { recursive: true, verbatimSymlinks: true });
  }
  run('npm', ['ci', '--ignore-scripts', '--no-audit', '--no-fund'], dir);
  run('npm', ['run', 'build'], dir);
  run('npm', ['pack', '--pack-destination', work], dir);
  packed = path.join(work, `${PLUGIN}-${pkg.version}.tgz`);
  return packed;
}

// --strict-peer-deps: a Capacitor outside the plugin's peer range fails the install.
function install(dir, ...packages) {
  run('npm', ['install', ...packages, '--save-exact', '--strict-peer-deps', '--no-audit', '--no-fund'], dir);
}

function cap(dir, ...capArgs) {
  const cli = path.join(dir, 'node_modules/@capacitor/cli/bin/capacitor');
  run(process.execPath, [cli, ...capArgs], dir, `cap ${capArgs.slice(0, 2).join(' ')}`);
}

/** A new app made with this Capacitor's CLI, before the plugin is installed. */
function newApp(name, platform, ...addOptions) {
  const dir = path.join(work, name);
  fs.mkdirSync(path.join(dir, 'www'), { recursive: true });
  fs.writeFileSync(path.join(dir, 'www/index.html'), '<!doctype html><title>App</title>\n');
  fs.writeFileSync(path.join(dir, 'package.json'), '{ "name": "plugin-app", "version": "1.0.0", "private": true }\n');
  fs.writeFileSync(
    path.join(dir, 'capacitor.config.json'),
    '{ "appId": "com.example.pluginapp", "appName": "Plugin app", "webDir": "www" }\n',
  );
  install(dir, ...['core', 'cli', platform].map((each) => `@capacitor/${each}@${version}`));
  try {
    cap(dir, 'add', platform, ...addOptions);
  } catch (error) {
    // Some 7.x CLIs make the Swift Package Manager project, then fail running `pod install` in it.
    // The `cap sync` that follows takes the project for what it is, and must succeed.
    if (!fs.existsSync(path.join(dir, platform, 'App/CapApp-SPM/Package.swift'))) throw error;
    console.log(`cap add failed after making the Swift Package Manager project: ${error.message}`);
  }
  return dir;
}

function iosApp(name, packageManager) {
  const dir = newApp(name, 'ios', '--packagemanager', packageManager);
  const project = path.join(dir, 'ios/App');
  const minimum = Number(/\.iOS\(\.v(\d+)\)/.exec(read(root, 'Package.swift'))[1]);
  // Capacitor 7's template targets iOS 14; the plugin needs 15.
  const raise = (text) =>
    text.replace(/(IPHONEOS_DEPLOYMENT_TARGET = |platform :ios, ')(\d+)\.\d+/g, (all, before, found) =>
      Number(found) < minimum ? `${before}${minimum}.0` : all,
    );
  for (const file of [path.join(project, 'App.xcodeproj/project.pbxproj'), path.join(project, 'Podfile')])
    if (fs.existsSync(file)) edit(file, raise);
  install(dir, tarball());
  cap(dir, 'sync', 'ios');
  return project;
}

function xcodebuild(project, container) {
  run(
    'xcodebuild',
    [
      'build',
      ...container,
      '-scheme',
      'App',
      '-destination',
      'generic/platform=iOS Simulator',
      '-configuration',
      'Debug',
      '-derivedDataPath',
      path.join(project, 'build'),
      '-scmProvider',
      'system',
      'CODE_SIGNING_ALLOWED=NO',
      '-quiet',
    ],
    project,
  );
}

const builds = {
  android: {
    missing: androidMissing,
    run() {
      const dir = newApp('android', 'android');
      install(dir, tarball());
      cap(dir, 'sync', 'android');
      expect(path.join(dir, 'android/capacitor.settings.gradle'), `':${PLUGIN}'`);
      expect(path.join(dir, 'android/app/src/main/assets/capacitor.plugins.json'), 'VideoObjectTrackingPlugin');
      run('./gradlew', ['assembleDebug', '--no-daemon'], path.join(dir, 'android'));
      // The plugin's own manifest asks for no network permission; this lists what the app ends up with.
      const merged = path.join(dir, 'android/app/build/intermediates/merged_manifests/debug');
      const manifest =
        fs.existsSync(merged) &&
        fs.readdirSync(merged, { recursive: true }).find((file) => file.endsWith('AndroidManifest.xml'));
      if (manifest) {
        const found = read(merged, manifest).matchAll(/<uses-permission[^>]*android:name="([^"]+)"/g);
        console.log(`permissions in the built app: ${[...found].map((each) => each[1]).join(', ')}`);
      }
    },
  },
  'ios-spm': {
    missing: spmMissing,
    run() {
      const project = iosApp('ios-spm', 'SPM');
      const manifest = path.join(project, 'CapApp-SPM/Package.swift');
      // Capacitor 7.0.0's CLI writes `branch: "main"`, the newest Capacitor of any major, and 7's
      // template targets iOS 14.
      edit(manifest, (text) =>
        text
          .replace(/(capacitor-swift-pm\.git", )branch: "main"/, `$1exact: "${version}"`)
          .replace(/\.iOS\(\.v14\)/, '.iOS(.v15)'),
      );
      expect(manifest, '"CapacitorVideoObjectTracking"');
      xcodebuild(project, ['-project', 'App.xcodeproj']);
      const resolved = 'App.xcodeproj/project.xcworkspace/xcshareddata/swiftpm/Package.resolved';
      const { pins } = JSON.parse(read(project, resolved));
      const built = pins.find(({ identity }) => identity === 'capacitor-swift-pm')?.state.version;
      if (built !== version) throw new Error(`the app was built with capacitor-swift-pm ${built}, not ${version}`);
    },
  },
  'ios-cocoapods': {
    missing: cocoapodsMissing,
    run() {
      const project = iosApp('ios-cocoapods', 'CocoaPods');
      expect(path.join(project, 'Podfile'), "'CapacitorVideoObjectTracking'");
      expect(path.join(project, 'Podfile.lock'), `- Capacitor (${version})`);
      xcodebuild(project, ['-workspace', 'App.xcworkspace']);
    },
  },
};

const results = [];
for (const id of platforms) {
  const missing = builds[id].missing();
  if (missing) {
    results.push({ id, status: 'skipped', reason: missing });
    continue;
  }
  console.log(`\n=== Capacitor ${version}: ${id}`);
  try {
    builds[id].run();
    results.push({ id, status: 'passed' });
  } catch (error) {
    console.error(error.message);
    results.push({ id, status: 'failed', reason: error.message });
  }
}

const ci = Boolean(env.CI) && env.CI !== 'false';
console.log(`\nCapacitor ${version}`);
for (const { id, status, reason } of results)
  console.log(`  ${status.padEnd(7)}  ${id.padEnd(13)}${reason ? `  ${reason}` : ''}`);
const passed = results.every(({ status }) => status === 'passed' || (status === 'skipped' && !ci));
if (!passed && results.every(({ status }) => status !== 'failed'))
  console.error('In CI every platform asked for must build.');
process.exitCode = passed ? 0 : 1;
