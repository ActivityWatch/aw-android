aw-android
==========

[![GitHub Actions badge](https://github.com/ActivityWatch/aw-android/workflows/Build/badge.svg)](https://github.com/ActivityWatch/aw-android/actions)
[![Play Store ratings](https://PlayBadges.pavi2410.me/badge/ratings?id=net.activitywatch.android&country=us)](https://play.google.com/store/apps/details?id=net.activitywatch.android)

The official ActivityWatch app for Android: tracks app usage on your device and shows it in the same web UI as the desktop version.

Available on Google Play and F-Droid:

<a title="Get it on Google Play" href="https://play.google.com/store/apps/details?id=net.activitywatch.android">
    <img src="https://play.google.com/intl/en_us/badges/images/generic/en_badge_web_generic.png" height="80px"/>
</a>
<a title="Get it on F-Droid" href="https://f-droid.org/en/packages/net.activitywatch.android/">
    <img src="https://fdroid.gitlab.io/artwork/badge/get-it-on.png" height="80px"/>
</a>

For other platforms, see [activitywatch.net/downloads](https://activitywatch.net/downloads/).


## Usage

Install the app from the [Play Store](https://play.google.com/store/apps/details?id=net.activitywatch.android), [F-Droid](https://f-droid.org/en/packages/net.activitywatch.android/), or the [GitHub releases](https://github.com/ActivityWatch/aw-android/releases).

### Pause web and media logging

Use **Pause web and media logging** in the navigation drawer, then confirm the
scope. The setting survives app/service restarts; use **Resume web and media
logging** in the same menu to resume. Android permissions stay enabled.

This pauses only ActivityWatch's live accessibility/browser and media collectors.
**App-usage and unlock history are still imported from Android**, including while
these collectors are paused. Unfinished browser visits and buffered media segments
are discarded at the boundary so they cannot span the paused interval. Previously
completed events may still finish writing. Existing data is not deleted and sync
continues normally.

### For Oculus Quest

> **Note** 
> At some point a Quest system upgrade broke the ability to allow ActivityWatch access to usage stats. This can be fixed by manually assigning the needed permission using adb: `adb shell appops set net.activitywatch.android android:get_usage_stats allow`

It's available [on SideQuest](https://sidequestvr.com/#/app/201). 


## Building

To build this app you first need to build aw-server-rust (`./aw-server-rust`) and aw-webui (`./aw-server-rust/aw-webui`).

If you haven't already, initialize the submodules with: `git submodule update --init --recursive`

### Building aw-server-rust

> **Note**
> If you don't want to go through the hassle of getting Rust up and running, you can download the jniLibs from [aw-server-rust CI artifacts](https://github.com/ActivityWatch/aw-server-rust/actions/workflows/build.yml) and place them in `mobile/src/main/jniLibs` manually instead of following this section.

To build aw-server-rust you need to have Rust nightly installed (with rustup). Then you can build it with:

```sh
export ANDROID_NDK_HOME=`pwd`/aw-server-rust/NDK  # The path to your NDK
pushd aw-server-rust && ./install-ndk.sh; popd    # This configures the NDK for use with Rust, and installs the NDK if missing
env RELEASE=false make aw-server-rust             # Set RELEASE=true to build in release mode (slower build, harder to debug)
```

> **Note**
> The Android NDK will be downloaded by `install-ndk.sh` to `aw-server-rust/NDK` if `ANDROID_NDK_HOME` not set. You can create a symlink pointing to the real location if you already have it elsewhere (such as /opt/android-ndk/ on Arch Linux).

### Building aw-webui

To build aw-webui you need a recent version of node/npm installed. You can then build it with `make aw-webui`.

### Putting it all together

Once both aw-server-rust and aw-webui is built, you can build the Android app as any other Android app using Android Studio.

### Browser instrumentation

CI runs the general instrumentation suite on API 29 AOSP and both
`WebWatcherTest` methods on the API 36 Google APIs x86_64 image with stock Chrome.
To reproduce the browser run after building the native libraries, connect only
a **disposable** emulator (SDK package `system-images;android-36;google_apis;x86_64`)
and run `make test-e2e-browser`. It changes Chrome startup flags and notification
permission, the debug app and accessibility settings. Use a fresh AVD.

The test serves HTML on device loopback and uses real Chrome, accessibility
events and the Rust datastore. It checks recorded origins and titles and that
unsubmitted text stays out of visits. Missing or disabled Chrome, skipped tests
and missing JUnit results fail the dedicated run. The ordinary `make test-e2e`
still discovers supported browsers on the connected device.

### Making a release

Use the **Release** workflow to bump the version, commit it, and create the
tag in one atomic step. This ensures the committed `versionName` matches the
tag (required for F-Droid, which builds from tagged source).

1. Go to **Actions → Release → Run workflow**
2. Enter the version number (e.g. `0.12.2`, without the `v` prefix)
3. Click **Run workflow**

To choose what the Play Store and F-Droid show as "What's new", put the text into
`fastlane/whats-new/{version}.txt` on master before you start the workflow: plain text,
at most 500 bytes. Without that file, the workflow generates a list from the commit titles.

The workflow will:
- Update `versionName` in `mobile/build.gradle`
- Commit the change to master
- Create and push tag `v{version}`
- Trigger the Build workflow (requires a `RELEASE_PAT` secret — a GitHub PAT with `repo` scope)

This will trigger a GitHub Actions workflow which will build the app and upload it to GitHub releases, and deploy it to the Play Store (including the metadata in `./fastlane/metadata/android`).

> **Note for maintainers:** Add a `RELEASE_PAT` secret (repo-scoped GitHub PAT) so
> the tag push from the Release workflow triggers the Build workflow. Without it,
> the Build workflow must be triggered manually after the tag is pushed.

### Research builds

A tag with a `-research` suffix (e.g. `v0.14.2b1-research`) is a study build:
it builds and publishes to **GitHub releases only** and is never pushed to the
Play Store. `scripts/assert-play-track.sh` resolves any `-research` tag to the
`none` track and the `release-fastlane` job skips it (fail-closed, so a
case-variant like `-Research` is also refused).

- **versionName**: the `-research` suffix is a distribution-channel marker, not
  a version component, so the Build workflow's versionName assertion strips it
  from both the tag and the committed `versionName` before comparing
  (`scripts/strip-research-suffix.sh`). A research tag `v0.14.2b1-research` is
  verified against the committed `0.14.2b1` — and a Release-workflow run with a
  `-research` input (which commits the suffixed `versionName`) also passes.
  The reverse is refused: a **plain** tag whose committed `versionName` carries
  `-research` fails the assertion, so a research-marked build can never reach
  Play production from a plain tag. Self-test:
  `scripts/strip-research-suffix.sh --self-test`.
- **F-Droid**: aw-android is [on F-Droid](https://f-droid.org/en/packages/net.activitywatch.android/),
  which builds from tagged source. Its `fdroiddata` update check
  (`UpdateCheckMode: Tags ^v[\d.]+$`) only matches plain release tags, so
  `-research` (and beta/dev) tags are ignored; keep it that way.
- **Signing**: a study needs one stable signing key for its duration so
  participants can install updates over the top of a sideloaded APK. Note that
  a future Play release may be re-signed by Play App Signing, which would break
  in-place upgrades for sideloaded installs — acceptable for a pilot that ends,
  but it should be planned for before any long-lived sideloaded distribution.

## More info

For more info, check out the main [ActivityWatch repo](https://github.com/ActivityWatch/activitywatch).
