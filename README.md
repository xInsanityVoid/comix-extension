# COMIX extension

Independent build of [Keiyoushi's COMIX extension](https://github.com/keiyoushi/extensions-source/tree/ff521c17bb3e503c01e658e8fac00b60a95829f3/src/en/comix), version **1.6.72**, build **106072**.

One extension provides two English sources. **Comix** keeps its original source ID, so existing library entries stay with Comix. **ComicK (via COMIX)** uses the public [ComicK catalog](https://comick.dev/) for discovery.

## Install or update

Refresh your reader's existing extension repository and update COMIX to **1.6.72**.

- [Release and checksums](https://github.com/xInsanityVoid/comix-extension/releases/tag/v1.6.72)
- [Android APK](https://github.com/xInsanityVoid/comix-extension/releases/download/v1.6.72/tachiyomi-en.comix-v1.6.72.apk)
- [Extension JAR](https://github.com/xInsanityVoid/comix-extension/releases/download/v1.6.72/tachiyomi-en.comix-v1.6.72.jar)

Use this URL to add the repository.

```text
https://raw.githubusercontent.com/xInsanityVoid/comix-extension/repo/index.pb
```

[Repository descriptor](https://raw.githubusercontent.com/xInsanityVoid/comix-extension/repo/repo.json). The repository uses Keiyoushi's protobuf format and requires extension API 1.6. The APK and index advertise build **106072**.

The release is signed with the same key as previous independent builds and can be installed over them. On Android, switching from the official Keiyoushi-signed APK requires uninstalling only that extension first.

## Choose a source

Use **Comix** to browse and read directly through COMIX. Use **ComicK (via COMIX)** to find a title in the ComicK catalog. Chapters and page images come from COMIX only when the extension can match the title there. Some catalog entries may have no matching chapters.

The new source uses the [ComicK catalog API](https://comick.dev/docs) for Popular, Latest, title search, covers and release information. You can also paste a ComicK title URL in search. Latest reflects catalog activity in multiple languages. The number in the description may be ahead of the English chapters available to read.

The extension searches COMIX by title and checks shared tracker IDs. If there are no shared IDs, it looks for a unique title or alias with the same year and format. It reports ambiguous matches so you can choose a series through Global Search. Saved chapters let later chapter checks skip both title searches.

Existing Comix titles stay in your library. Opening the same title through the new source creates a separate entry if you add it to the library. You can keep reading your original entries without migrating them.

Both sources use comix.li by default for COMIX requests. The alternate mirror is comix.ws.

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

The optional `probeComicK` task checks live ComicK search, covers and pagination. The offline tests use five paired catalog and reader examples to check title matching and chapter availability.

The signing certificate has SHA-256 fingerprint `f3d9ad42724b8269e1f0b78339fafa150da8c436b811e17225ad9759260b7264`. Independently signed rebuilds have a different fingerprint.

This repository is independent of Keiyoushi, COMIX and ComicK. Code is based on Keiyoushi under Apache-2.0 as described in [LICENSE](LICENSE). Exported API recovery is adapted from [PR #20223](https://github.com/keiyoushi/extensions-source/pull/20223), including its readable sources at commit 794e11a. These fixes were prepared and published with AI assistance.
