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
