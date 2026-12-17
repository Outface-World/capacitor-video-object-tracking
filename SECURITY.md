# Security policy

## Supported versions

The newest release gets security fixes.

## Reporting a vulnerability

Report it privately through GitHub: open
<https://github.com/Outface-World/capacitor-video-object-tracking/security/advisories/new>
("Report a vulnerability" on the repository's Security tab). Do not open a public issue for it.

Say which version and platform, what an attacker can do, and how to reproduce it.

## What the plugin touches

- It reads the video file an app names, by file path or content URI, and nothing else of the
  app's data.
- It makes no network request and declares no network permission. A network URL is refused.
- On Android a job's rows are kept in the app's cache directory
  (`<cache>/video-object-tracking/`) until the job is cancelled or released. They hold positions
  and times, not pictures.
