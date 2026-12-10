# COMIX extension fix

Independent build of [Keiyoushi's COMIX extension](https://github.com/keiyoushi/extensions-source/tree/ff521c17bb3e503c01e658e8fac00b60a95829f3/src/en/comix), version **1.6.70**, build **106070**.

Restores chapter refresh and switches the default COMIX mirror to comix.li. Existing library entries and old COMIX links work with the new domain.

## Install or update

Refresh your reader's existing extension repository and update COMIX to **1.6.70**.

- [Release and checksums](https://github.com/xInsanityVoid/comix-extension/releases/tag/v1.6.70)
- [Android APK](https://github.com/xInsanityVoid/comix-extension/releases/download/v1.6.70/tachiyomi-en.comix-v1.6.70.apk)
- [Extension JAR](https://github.com/xInsanityVoid/comix-extension/releases/download/v1.6.70/tachiyomi-en.comix-v1.6.70.jar)

Repository URL:

```text
https://raw.githubusercontent.com/xInsanityVoid/comix-extension/repo/index.pb
```

[Repository descriptor](https://raw.githubusercontent.com/xInsanityVoid/comix-extension/repo/repo.json). The repository uses Keiyoushi's protobuf format and requires extension API 1.6. The APK and index advertise build **106070**.

The release is signed with the same key as previous independent builds and can be installed over them. On Android, switching from the official Keiyoushi-signed APK requires uninstalling only that extension first.

## Chapter refresh and domain

The chapter list uses the same site request client as the chapter reader. A site update broke the old discovery logic, even when the website itself displayed chapters. The extension still fetches up to 100 entries per request and can stop when it reaches a known chapter. Browse capture also handles JSON sent as bytes by the site's client.

The default mirror is now comix.li, with comix.ws available in source settings. The old comix.to domain redirects to comix.li. [Keiyoushi domain update](https://github.com/keiyoushi/extensions-source/pull/21842)

In desktop WebKit on December 10, 2026, “Got a Gallery in the Wild” returned 151 chapter entries, “Martial Arts Alone” returned 199, and “The Shepherd Wizard” returned 404. These totals include multiple uploads of the same chapter. A saved-chapter refresh used one request, and the tested chapter returned its page list on both mirrors. Title search, empty results, Popular, and Latest passed on both mirrors.

All 49 JavaScript and 55 Kotlin regression tests passed. Release lint reported 0 errors. APK and JAR signatures, assets, source identity, and build number were verified.

## Rebuild

Apply `comix-fix.patch` to upstream revision `ff521c17bb3e503c01e658e8fac00b60a95829f3`, configure an Android SDK, and run:

```text
gradlew :src:en:comix:spotlessApply :src:en:comix:lintRelease :src:en:comix:assembleRelease
```

Run regression tests:

```text
node --experimental-vm-modules --test tests/*.test.cjs
/path/to/upstream/gradlew -p tests/memo test
```

The Kotlin harnesses compile the production chapter memo helper, filters, and DTOs. They extract the production refresh, URL, header, page-building, and fallback methods with host model stubs. The opt-in `probeImages` task takes `-PpagesFile=/absolute/path/to/live-chapter-payload.json`, deliberately fails each sampled primary host, and downloads images through the production fallback interceptor. The opt-in `probeCovers` task takes `-PcoversFile=/absolute/path/to/captured-browse.json`, maps cover URLs, and downloads samples on both mirrors.

Signing certificate SHA-256 is `f3d9ad42724b8269e1f0b78339fafa150da8c436b811e17225ad9759260b7264`. Independently signed rebuilds have a different fingerprint.

This repository is independent of Keiyoushi and COMIX. Code is based on Keiyoushi under Apache-2.0 as described in [LICENSE](LICENSE). Exported API recovery is adapted from [PR #20223](https://github.com/keiyoushi/extensions-source/pull/20223), including its readable sources at commit 794e11a. These fixes were prepared and published with AI assistance.
