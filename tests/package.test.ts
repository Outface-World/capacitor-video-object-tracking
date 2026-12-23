import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';

const root = path.resolve(__dirname, '..');
const read = (...parts: string[]) => fs.readFileSync(path.join(root, ...parts), 'utf8');
const pkg = JSON.parse(read('package.json'));

describe('the supported versions', () => {
  it('Capacitor 7 and 8', () => {
    expect(pkg.peerDependencies['@capacitor/core']).toBe('>=7.0.0 <9.0.0');
    expect(read('Package.swift')).toContain('capacitor-swift-pm.git", "7.0.0"..<"9.0.0"');
  });

  it('Android API 24', () => {
    expect(read('android', 'build.gradle')).toMatch(/minSdkVersion .*: 24\n/);
  });

  it('iOS 15, for Swift Package Manager and CocoaPods', () => {
    expect(read('Package.swift')).toContain('platforms: [.iOS(.v15)]');
    expect(read('CapacitorVideoObjectTracking.podspec')).toContain("s.ios.deployment_target = '15.0'");
  });
});

describe('the Android manifest', () => {
  const manifest = read('android', 'src', 'main', 'AndroidManifest.xml');
  const declared = [...manifest.matchAll(/<uses-permission\s+android:name="([^"]+)"/g)].map((m) => m[1]).sort();

  it('asks for no network permission', () => {
    expect(declared).not.toContain('android.permission.INTERNET');
    expect(declared).not.toContain('android.permission.ACCESS_NETWORK_STATE');
    expect(declared).not.toContain('android.permission.ACCESS_WIFI_STATE');
  });

  it('declares the permissions the README lists', () => {
    const readme = read('README.md');
    const section = readme.slice(readme.indexOf('## Android permissions'), readme.indexOf('## Example app'));
    const listed = [...section.matchAll(/`(android\.permission\.[A-Z_]+)`/g)].map((m) => m[1]).sort();
    expect([...new Set(listed)]).toEqual(declared);
  });
});

describe('the published package', () => {
  it('holds the plugin and nothing of the example app or the tests', () => {
    expect(pkg.files).toEqual([
      'android/src/main/',
      'android/build.gradle',
      'android/proguard-rules.pro',
      'dist/',
      'ios/Sources',
      'Package.swift',
      'CapacitorVideoObjectTracking.podspec',
    ]);
  });
});

function sources(dir: string, extension: string): string[] {
  return (fs.readdirSync(path.join(root, dir), { recursive: true }) as string[])
    .filter((file) => file.endsWith(extension))
    .map((file) => path.join(dir, file));
}

describe('the native code', () => {
  it('uses no network API on either platform', () => {
    const files = [...sources('android/src/main', '.java'), ...sources('ios/Sources', '.swift')];
    expect(files.length).toBeGreaterThan(10);
    const network =
      /\bjava\.net\.(?!URI\b)|\bjavax\.net\b|HttpURLConnection|okhttp|\bURLSession\b|NSURLConnection|\bimport Network\b|CFNetwork|WebSocket/;
    expect(files.filter((file) => network.test(read(file)))).toEqual([]);
  });

  it('puts no constraint, so no network condition, on its WorkManager jobs', () => {
    const files = sources('android/src/main', '.java');
    expect(files.some((file) => /OneTimeWorkRequest/.test(read(file)))).toBe(true);
    expect(files.filter((file) => /\bConstraints\b|setConstraints|NetworkType/.test(read(file)))).toEqual([]);
  });
});

describe('the workflows', () => {
  const ci = read('.github', 'workflows', 'ci.yml');
  const release = read('.github', 'workflows', 'release.yml');

  it("run on GitHub's runners only", () => {
    const runners = [...`${ci}\n${release}`.matchAll(/runs-on: (\S+)/g)].map((m) => m[1]);
    expect(runners.length).toBeGreaterThan(0);
    expect(
      runners.filter((runner) => runner !== 'ubuntu-latest' && runner !== 'macos-15' && runner !== 'macos-15-intel'),
    ).toEqual([]);
  });

  it('check every pull request: build, lint, the three unit suites and both Capacitors on both platforms', () => {
    expect(ci).toMatch(/^on:\n {2}push:\n {4}branches:\n {6}- main\n {2}pull_request:\n/m);
    for (const script of ['build', 'lint', 'test:android', 'test:ios', 'verify'])
      expect(ci).toContain(`npm run ${script}\n`);
    expect(ci).toContain('npm test\n');
    expect(ci).toContain("capacitor: ['7', '8']");
    expect(ci).toContain('--platforms android\n');
    expect(ci).toMatch(/- capacitor: '7'\n\s+xcode: \S+\n\s+- capacitor: '8'\n/);
    expect(ci).toContain('--platforms ios-spm,ios-cocoapods\n');
  });

  it('publish to npm only from a published GitHub release', () => {
    expect(release).toMatch(/^on:\n {2}release:\n {4}types: \[published\]\n {2}workflow_dispatch:\n/m);
    expect(ci).not.toContain('npm publish');
    const jobs = release.slice(release.indexOf('\njobs:')).split(/\n {2}(?=[\w-]+:\n)/);
    const publishing = jobs.filter((job) => /npm publish(?! --dry-run)/.test(job));
    expect(publishing).toHaveLength(1);
    expect(publishing[0]).toContain("if: github.event_name == 'release' && github.event.action == 'published'");
    const withToken = jobs.filter((job) => job.includes('id-token: write'));
    expect(withToken).toEqual(publishing);
  });
});
