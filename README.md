# Comix and ComicK extensions

This repository offers two independently installable English extensions for Tachimanga and compatible readers.

| Extension | Version | What it does | Downloads |
| --- | --- | --- | --- |
| **ComicK** | 1.6.1 (106001) | Browse ComicK and choose from available English releases from COMIX and KOMA Scans | [JAR](https://github.com/xInsanityVoid/comix-extension/releases/download/v1.6.73/tachiyomi-en.comickreader-v1.6.1.jar) · [APK](https://github.com/xInsanityVoid/comix-extension/releases/download/v1.6.73/tachiyomi-en.comickreader-v1.6.1.apk) |
| **Comix** | 1.6.73 (106073) | Browse COMIX directly with its original filters and preferences | [JAR](https://github.com/xInsanityVoid/comix-extension/releases/download/v1.6.73/tachiyomi-en.comix-v1.6.73.jar) · [APK](https://github.com/xInsanityVoid/comix-extension/releases/download/v1.6.73/tachiyomi-en.comix-v1.6.73.apk) |

## Install in Tachimanga

1. Refresh your extension repository. If you already use this repository, keep the same URL.
2. If you have **Comix 1.6.72**, update Comix to **1.6.73** first. This frees the source ID that the bundled ComicK used.
3. Install **ComicK 1.6.1** from Extensions. Open **ComicK (EN)** in Sources and search for your title. ComicK can run by itself.
4. For multiple translations, open a series and tap **Scanlators** under the chapter count. Include all groups and turn off **Priority** if it hides other versions. Check [Tachimanga's settings](https://tachimanga.app/docs/changelogs.html) for duplicate skipping during reading.

For a new repository, add this URL in your reader.

```text
https://raw.githubusercontent.com/xInsanityVoid/comix-extension/repo/index.pb
```

Both extensions use API 1.6 and the same signing key as earlier independent builds. [Release and checksums](https://github.com/xInsanityVoid/comix-extension/releases/tag/v1.6.73) · [Repository descriptor](https://raw.githubusercontent.com/xInsanityVoid/comix-extension/repo/repo.json)

## Library and chapter choices

Comix keeps its existing source ID. The separate ComicK keeps the source ID and title paths from **ComicK (via COMIX)** in Comix 1.6.72. The obsolete **Comick Multi 1.4.62** has different source IDs. Use [source migration](https://tachimanga.app/help/guides/source-migration.html) for those library entries. Check the replacement title and reading progress before removing anything.

ComicK uses the [ComicK catalog](https://comick.dev/about) for search, Popular, Latest, covers and series details. A catalog chapter number can be ahead of the English translations. Readable editions depend on the two supported providers. The original ComicK archive and its other languages are unavailable here.

COMIX releases retain the group name when supplied and use the upload ID to separate revisions. KOMA rows carry the provider name because its listings omit the original translator. Each version opens its own chapter. A release on both providers may contain identical pages.

The first load can take longer for series with many versions. Library refreshes query both providers in parallel and check whether the saved and incoming releases account for the archive. If one provider fails, the extension keeps its saved chapters while the other can still update. Turn off **Faster COMIX refreshes** in ComicK settings to request a full COMIX archive. The preferred mirror setting applies to COMIX requests.

## Build and test

Apply `comix-fix.patch` with `git apply` in a checkout of [Keiyoushi extensions-source at the pinned revision](https://github.com/keiyoushi/extensions-source/tree/ff521c17bb3e503c01e658e8fac00b60a95829f3). Configure the Android SDK and run the following command.

```text
gradlew :src:en:comix:spotlessApply :src:en:comickreader:spotlessApply :src:en:comix:lintRelease :src:en:comickreader:lintRelease :src:en:comix:assembleRelease :src:en:comickreader:assembleRelease
```

Run the offline regression tests from this repository.

```text
node --experimental-vm-modules --test tests/*.test.cjs
/path/to/upstream/gradlew -p tests/memo test
```

The Kotlin tests compile production code with host model stubs. Optional tasks include `probeComicK` for live catalog pagination and covers, `probeImages` with `-PpagesFile=/path/to/chapter-payload.json` for image fallback, and `probeCovers` with `-PcoversFile=/path/to/browse.json` for representative covers.

The signing certificate has SHA-256 fingerprint `f3d9ad42724b8269e1f0b78339fafa150da8c436b811e17225ad9759260b7264`. Independently signed rebuilds have a different fingerprint.

This project is independent of Keiyoushi, COMIX, ComicK and KOMA Scans. The code derives from Keiyoushi under [Apache-2.0](LICENSE) and incorporates work from [PR #20223](https://github.com/keiyoushi/extensions-source/pull/20223). These changes were prepared and published with AI assistance.
