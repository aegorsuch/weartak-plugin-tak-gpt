# WearTAK TAK GPT Plugin

`weartak-plugin-tak-gpt` is a Wear OS plugin app for chatting with TAK GPT as a WearTAK
server contact. Its base version is `5.9.0`, and its application ID is
`com.weartak.plugin.takgpt`.

## Purpose and Capabilities

<a id="what-it-includes"></a>

### What it includes

- press-and-hold microphone with bundled offline English speech-to-text and submit on release
- local WearTAK command catalog, including navigation, titled marker drops, and alerts
- optional private on-watch voice diagnostics
- a bound WearTAK plugin service
- repo-local SDK artifacts under `app/libs/`

The OS launcher and WearTAK home-grid shortcut both open the microphone interface. Chat
dispatch is disabled until a private route to TAK GPT can be verified; the plugin does not
fabricate replies.

Local commands are matched by exact command label, optionally prefixed by source label.
Say `List commands` or `What can I say?` to show available local commands.
With a compatible host, `What time is it?` and `What is Zulu time?` read the device clock.
`Current route target point` and `How many route points?` query an active route. The target
is a one-based geometry index; the total includes control vertices, not only checkpoints.
With compatible host map commands, `Center on Alpha Team 1` or `Lock on Home Base` targets a
contact or point and opens the map. Say its exact callsign or point title; duplicate names are
not selected automatically. Center moves the map once; lock follows the target.
Marker drops also accept `Drop Friendly 2525D at my location with title Pizza` and
`Drop 2525D point at my location with title Pizza`; the latter defaults to Friendly.
`Drop point`, `Place a point`, `Call a point`, or `Drop friendly at me` requests a Friendly point titled `Point`
through WearTAK's command catalog. Requests such as `Call a hostile marker named Gate` preserve type and title.
Title can be any non-empty spoken text. Marker affiliations are limited to Friendly, Unknown,
Hostile, and Neutral; `2525D` does not select an arbitrary symbol code.
`Clear recent point` targets the most recent local marker; `Clear point labeled Pizza` or
`Remove the marker named Pizza` targets
an exact, unambiguous title. Both require WearTAK confirmation. Manual alerts use saved labels
and also require WearTAK confirmation. Unmatched commands are not dispatched as chat.
Navigation can open supported WearTAK screens and, with a compatible host, connected plugins
by their catalog names, such as `Open Example Tool`.
Voice logging is opt-in; hold the Logs toggle to view, share, or clear recognized phrases and outcomes.

## Status

Plugin identity and version are configured. Hold-to-talk is available.
Voice input uses a bundled Vosk US English model, runs entirely on-device, and requires runtime
microphone permission. Releasing the microphone submits the recognized command or message; host
command confirmations still apply. The model archive adds about 41 MB to the app, expands to about 71 MB in
app-private no-backup storage on first use, and uses roughly 300 MB of runtime memory. There is
no network speech fallback or always-on listening. The friendly-marker command also requires
runtime precise-location permission and a working GPS fix. Outbound chat and in-plugin reply
display are not currently available.
Release readiness, deployment history, and a supported WearTAK version matrix remain
undocumented. Build and publishing workflows below describe automation, not release
certification.

## Point of Contacts

Maintainer and support contacts are undocumented in this repository.

## Ports Required

No plugin-owned TCP or UDP listener or Internet permission is declared. Microphone access
uses Android's `RECORD_AUDIO` runtime permission and the bundled offline Vosk model; audio
is not sent to a speech-recognition service. Host communication uses Android Binder through
the exported plugin service, protected by the signature-level
`com.weartak.plugin.permission.BIND_PLUGIN` permission.
WearTAK host network requirements are undocumented here.

Build and publishing automation needs outbound HTTPS access to configured dependency
repositories, Gradle distribution services, TAK infrastructure, and GitHub; these are
development/CI requirements, not plugin runtime listener ports.

## Equipment Required

- A Wear OS watch declaring `android.hardware.type.watch`, running Android API 30 or later.
- A compatible WearTAK host for exercising host-dependent actions. Host binding requires
  signing compatible with the manifest's signature-level permission; a launcher alone
  does not establish a host connection.
- A microphone and about 71 MB of free storage for the unpacked bundled English model; the APK
  also includes its 41 MB archive. Speech processing uses about 300 MB of runtime memory.
- GPS hardware and precise-location permission for `Drop Friendly at my location`.
- For development, an Android SDK with platform 34 and JDK 17; the repository includes
  the Gradle wrapper.

## Equipment Supported

The manifest requires watch hardware; the app targets API 34 with minimum API 30.
Tested watch models, emulator configurations, and firmware versions are undocumented.
These manifest constraints are not a device certification list.

## Compilation

<a id="build-and-test"></a>

### Build and test

```bash
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
```

The project expects a local Android SDK and JDK 17.

On Windows, use `.\gradlew.bat :app:assembleDebug` and
`.\gradlew.bat :app:testDebugUnitTest`.

Debug plugin menu label is `TAK GPT Dev`; its OS launcher label is `WearTAK Plugin TAK GPT Dev`.
Development APKs are built locally and published as separate GitHub prereleases; they
never replace the TAK.gov-signed rolling release. Run
`.\scripts\publish-local-dev.ps1` from a checkout whose source commit exists on the GitHub
mirror. It builds the debug variant with the local Android SDK, then uploads the APK and
SHA-256 file to a uniquely tagged prerelease. The upload requires GitHub CLI authentication
with release-write access to `aegorsuch/weartak-plugin-tak-gpt`. Debug APKs use the
WearTAK Dev signing key and require a matching WearTAK development host. Set
`WEARTAK_DEBUG_KEYSTORE_FILE`, `WEARTAK_DEBUG_STORE_PASSWORD`, `WEARTAK_DEBUG_KEY_ALIAS`,
and `WEARTAK_DEBUG_KEY_PASSWORD` before publishing. The publisher rejects dirty source and
APKs without the expected Dev signer or watch ABI. Published Dev builds use a version code
based on UTC seconds since 2020 so newer builds can be offered as updates.
The debug manifest uses the WearTAK development host's signature permission, avoiding duplicate
permission ownership when multiple development plugins are installed.

## Developer Notes

### README standard for derived plugins

When using this repository as a scaffold, retain these H2 categories in this order:
Purpose and Capabilities; Status; Point of Contacts; Ports Required; Equipment Required;
Equipment Supported; Compilation; Developer Notes; License. Replace template descriptions
with verified project facts, keep project-specific build/testing/publishing and security
details as subsections, and preserve links and anchors. Mark unknown facts as undocumented;
use N/A only when genuinely inapplicable. Derived plugins should declare
`GPL-3.0-or-later` for original project code by default and include the complete GPLv3
text in `LICENSE`. Preserve existing notices and third-party terms; verify ownership
and dependency licensing before publishing rather than relicensing third-party code.

<a id="project-layout"></a>

### Project layout

This repository uses the conventional Android application structure:

- `build.gradle.kts` — project-level plugin declarations
- `settings.gradle.kts` — project settings and `:app` module inclusion
- `app/build.gradle.kts` — Android application configuration, dependencies, and build types
- `app/src/` — plugin source, manifest, resources, assets, and tests
- `app/libs/` — bundled WearTAK SDK AAR artifacts

See [SDK_SOURCES.md](SDK_SOURCES.md) for the corresponding SDK and transport-overlay
sources and AAR hashes.

The launcher icon uses TAK GPT's existing icon from
[raytheonbbn/tak-gpt](https://github.com/raytheonbbn/tak-gpt/blob/main/tak-plugin-ui/public/tak-gpt-icon.png);
preserve the upstream GPL-3.0 license.

<a id="forge-release-pipeline"></a>

### Forge release pipeline

`.gitlab-ci.yml` runs publisher/checklist tests and unsigned debug tests for merge requests,
the default branch, and version tags. Protected `main` pushes on the canonical TAK.gov
project build a production-signed APK, verify its WearTAK production certificate, and
publish it to the GitHub rolling release. Protected `vX.Y.Z[.B]` tags on TAK.gov build
official signed release artifacts. A verified publish dispatches the GitHub workflow,
which creates one release-testing issue per GitLab pipeline.

Before enabling publishing, configure the TAK.gov CI/CD variable `TAK_GPT_GITHUB_TOKEN` as
masked and protected, with Contents read/write and repository-dispatch access only to the
GitHub mirror. Set `GITHUB_RELEASE_APPLICATION_ID` to the `applicationId` in
`app/build.gradle.kts`. Also configure GitHub repository variable `RELEASE_TESTING_TAG` to
`TAK.gov-Forge-CI-CD-Pipeline-Release` and `RELEASE_TESTER` to an eligible GitHub username.
Protect `main` and `v*` release tags on TAK.gov, and protect the fixed release tag on
GitHub. The fixed GitHub tag must already exist on a commit present in the mirror; the
publisher never creates or moves it.

The WearTAK production-signing variables `WEARTAK_RELEASE_KEYSTORE_B64`,
`RELEASE_STORE_PASSWORD`, `RELEASE_KEY_ALIAS`, and `RELEASE_KEY_PASSWORD` must be available
to protected jobs (they may be inherited from the `weartak-plugins` group). Keep all
signing and GitHub tokens protected; never commit them. The pipeline is hard-gated to
`git.tak.gov/weartak-plugins/weartak-plugin-tak-gpt` and
`aegorsuch/weartak-plugin-tak-gpt`. `settings.gradle.kts` uses TAK Artifactory when
token-service credentials are available and falls back to Google Maven Central and the
Gradle plugin portal for local builds.

Set `GITHUB_RELEASE_APPLICATION_ID` to `com.weartak.plugin.takgpt`. Local builds use base
version `5.9.0`; debug builds install as `com.weartak.plugin.takgpt.dev`. CI builds append
the GitLab pipeline IID and short commit SHA to version metadata, while release APKs retain
the base application ID. The publisher rejects APK metadata that does not match its
configured application ID.

Published APK filenames follow `WearTAK-Plugin-<PluginName>-<version>-p<pipeline>.apk`,
for example `WearTAK-Plugin-Sextant-5.8.4-p42.apk`. The pipeline is the GitLab
project pipeline IID, not the global pipeline ID. An existing `-p<pipeline>` suffix
is included only once and must match the publishing pipeline; `+` build metadata
is omitted from filenames. Android version metadata, application labels, package IDs,
signed APK bytes, and release tags remain unchanged.

The publisher verifies uploaded bytes before publishing the release and retains existing
assets. For naming migrations, upload the new filename alongside the old asset, verify its
SHA256, then update download links and checksum filename references. Renaming an existing
GitHub asset changes its download URL; it does not preserve old filename links.

<a id="notes"></a>

### Notes

- Debug builds use the standard Android debug keystore when no custom signing values are supplied.
- GitLab or local custom signing can be supplied with the `WEARTAK_DEBUG_*` and `WEARTAK_RELEASE_*`
  environment variables. A root-level `signing.properties` file using the corresponding short
  property names is supported for local builds and must not be committed.
- The WearTAK SDK is consumed from the repo-local `app/libs/` directory.
- Keystore directories are intentionally not included in this template. Shared signing backups
  are retained centrally under `WT-Plugin-Docs/signing-backups/`.
- The plugin's product constraints and current integration boundary are recorded in
  [`PRODUCT.md`](PRODUCT.md).

## License

Original project code is licensed under the GNU General Public License, version 3
or (at your option) any later version (`GPL-3.0-or-later`). See [LICENSE](LICENSE)
for the complete GPLv3 text.

This declaration covers the repository owner's original code only, not third-party
code or bundled artifacts. Existing notices and third-party licensing obligations
remain in effect. In particular, `gradlew` and `gradlew.bat` retain their Apache-2.0
copyright and license notices; Gradle wrapper components are not relicensed here.
The bundled WearTAK SDK AARs in `app/libs/` are local integration artifacts and require
verification against the canonical SDK release before publication.
Vosk Android, the bundled Vosk small US English model, and JNA notices are recorded in
[`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md); the Apache-2.0 license text is also
packaged under `app/src/main/assets/licenses/`. Other dependencies retain their respective
licenses. Verify those terms and preserve required notices before redistributing source or APKs;
this GPL declaration does not grant rights to third-party components.
