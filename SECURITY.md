# Security policy

## Supported versions

The newest release gets security fixes.

## Reporting a vulnerability

Report it privately through GitHub: open
<https://github.com/Outface-World/capacitor-video-object-tracking/security/advisories/new>
("Report a vulnerability" on the repository's Security tab). Do not open a public issue for it.

Say which version and platform, what an attacker can do, and how to reproduce it.

## What the plugin touches

- It reads the video file an app names, by file path or content URI, and the model file an app
  names, by file path or a path inside the app's bundle, and nothing else of the app's data.
- On iOS a `.mlpackage` model is compiled on its first load and the compiled copy is kept in the
  app's caches (`<Caches>/video-object-tracking/models/`) between launches.
- It makes no network request and declares no network permission. A network URL is refused.
- On Android a job's rows are kept in the app's files that are not backed up
  (`<no-backup files>/video-object-tracking/`) until the app releases the job with `cancel()`.
  They hold positions and times, not pictures. The folder also names the `content://` video of
  each job whose read access the plugin keeps, and, for a job that finds its subject again, the
  model's path, the options that loaded it and the subject's label.
- For a `content://` video on Android the plugin keeps the read access the app was given
  (`takePersistableUriPermission`) until the job ends, then gives it up. It takes no other access.
