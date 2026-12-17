// `npm run test:ios:simulator -- <simulator UDID>`: runs the core's XCTest suite on an iOS
// simulator, where the frame reader decodes with the simulator's own AVFoundation. The simulator
// must be booted. `xcrun simctl list devices` prints the UDIDs. See CONTRIBUTING.md.
import { spawnSync } from 'node:child_process';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const [udid, ...rest] = process.argv.slice(2);
if (!udid || rest.length || !/^[0-9A-Fa-f-]{25,36}$/.test(udid)) {
  console.error('usage: npm run test:ios:simulator -- <simulator UDID>');
  process.exit(2);
}

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const { status, signal } = spawnSync(
  'xcodebuild',
  [
    'test',
    '-scheme',
    'VideoObjectTrackingCoreTests-Package',
    '-destination',
    `platform=iOS Simulator,id=${udid}`,
    '-derivedDataPath',
    '.build/simulator',
    '-quiet',
  ],
  { cwd: path.join(root, 'ios/CoreTests'), stdio: 'inherit' },
);
process.exitCode = signal ? 1 : (status ?? 1);
