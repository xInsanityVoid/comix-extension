# COMIX extension fix

Independent build of [Keiyoushi's COMIX extension](https://github.com/keiyoushi/extensions-source/tree/ff521c17bb3e503c01e658e8fac00b60a95829f3/src/en/comix), version **1.6.71**, build **106071**.

This update reduces duplicate chapter requests during library refreshes and makes WebView timeout messages more specific.

## Install or update

Refresh your reader's existing extension repository and update COMIX to **1.6.71**.

- [Release and checksums](https://github.com/xInsanityVoid/comix-extension/releases/tag/v1.6.71)
- [Android APK](https://github.com/xInsanityVoid/comix-extension/releases/download/v1.6.71/tachiyomi-en.comix-v1.6.71.apk)
- [Extension JAR](https://github.com/xInsanityVoid/comix-extension/releases/download/v1.6.71/tachiyomi-en.comix-v1.6.71.jar)

Use this URL to add the repository.

```text
https://raw.githubusercontent.com/xInsanityVoid/comix-extension/repo/index.pb
```

[Repository descriptor](https://raw.githubusercontent.com/xInsanityVoid/comix-extension/repo/repo.json). The repository uses Keiyoushi's protobuf format and requires extension API 1.6. The APK and index advertise build **106071**.

The release is signed with the same key as previous independent builds and can be installed over them. On Android, switching from the official Keiyoushi-signed APK requires uninstalling only that extension first.

## Library refresh

The extension skips an extra chapter list request that can make the next title wait in the queue. It still checks the newest uploads first and can stop at a saved chapter. The request pacing stays in place.

In a desktop WebKit test on December 19, 2026, refreshing three saved titles in sequence took 9.17 seconds on 1.6.71 and 17.67 seconds on 1.6.70. The test simulated native request pacing and returned the same 300 entries in the same order. The three titles were *Got a Gallery in the Wild*, *The Unlimited Bacteriomancer*, and *The Maxed-Out Player*. Timing on iPhone may differ.

When you open a chapter, the extension can now request the page list from the title page. This avoids starting a second copy of the same request in the website's reader. Older links still work through the original reader route. WebView timeouts identify the operation and mirror, including the chapter list page when available.

COMIX uses comix.li by default. You can switch to comix.ws in the source settings.

## Rebuild

Apply `comix-fix.patch` to upstream revision `ff521c17bb3e503c01e658e8fac00b60a95829f3`, configure an Android SDK, and run the following command.

```text
gradlew :src:en:comix:spotlessApply :src:en:comix:lintRelease :src:en:comix:assembleRelease
```

Run the regression tests from the root of this repository.

```text
node --experimental-vm-modules --test tests/*.test.cjs
/path/to/upstream/gradlew -p tests/memo test
```

The Kotlin tests compile production code with reader model stubs. The optional `probeImages` task takes `-PpagesFile=/absolute/path/to/live-chapter-payload.json` and checks whether alternate servers work after a simulated primary failure. The optional `probeCovers` task takes `-PcoversFile=/absolute/path/to/captured-browse.json` and downloads representative covers.

The signing certificate has SHA-256 fingerprint `f3d9ad42724b8269e1f0b78339fafa150da8c436b811e17225ad9759260b7264`. Independently signed rebuilds have a different fingerprint.

This repository is independent of Keiyoushi and COMIX. Code is based on Keiyoushi under Apache-2.0 as described in [LICENSE](LICENSE). Exported API recovery is adapted from [PR #20223](https://github.com/keiyoushi/extensions-source/pull/20223), including its readable sources at commit 794e11a. These fixes were prepared and published with AI assistance.
