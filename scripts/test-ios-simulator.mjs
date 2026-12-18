// `npm run test:ios:simulator -- <simulator UDID>`: runs the core's XCTest suite on an iOS
// simulator, where the frame reader decodes with the simulator's own AVFoundation, and prints how
// many tests passed. The simulator must be booted. `xcrun simctl list devices` prints the UDIDs.
// See CONTRIBUTING.md.
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const [udid, ...rest] = process.argv.slice(2);
if (!udid || rest.length || !/^[0-9A-Fa-f-]{25,36}$/.test(udid)) {
  console.error('usage: npm run test:ios:simulator -- <simulator UDID>');
  process.exit(2);
}

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const cwd = path.join(root, 'ios/CoreTests');
const results = '.build/simulator/results.xcresult';
fs.rmSync(path.join(cwd, results), { recursive: true, force: true });
const { status } = spawnSync(
  'xcodebuild',
  [
    'test',
    '-scheme',
    'VideoObjectTrackingCoreTests-Package',
    '-destination',
    `platform=iOS Simulator,id=${udid}`,
    '-derivedDataPath',
    '.build/simulator',
    '-resultBundlePath',
    results,
    '-quiet',
  ],
  { cwd, stdio: 'inherit' },
);

const summary = spawnSync('xcrun', ['xcresulttool', 'get', 'test-results', 'summary', '--path', results], {
  cwd,
  encoding: 'utf8',
});
if (summary.status === 0) {
  const { result, totalTestCount, passedTests, failedTests, devicesAndConfigurations } = JSON.parse(summary.stdout);
  const device = devicesAndConfigurations?.[0]?.device;
  const where = device ? ` on ${device.modelName ?? device.deviceName}, iOS ${device.osVersion}` : '';
  console.log(`${result}: ${passedTests} of ${totalTestCount} tests passed, ${failedTests} failed${where}`);
}
process.exitCode = status === 0 ? 0 : 1;
