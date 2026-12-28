# Comix and ComicK extensions

This repository offers two independently installable English extensions for Tachimanga and compatible readers.

| Extension | Version | What it does | Downloads |
| --- | --- | --- | --- |
| **ComicK** | 1.6.7 (106007) | Browse ComicK and choose English releases from six sites | [JAR](https://github.com/xInsanityVoid/comix-extension/releases/download/comick-v1.6.7/tachiyomi-en.comickreader-v1.6.7.jar) · [APK](https://github.com/xInsanityVoid/comix-extension/releases/download/comick-v1.6.7/tachiyomi-en.comickreader-v1.6.7.apk) |
| **Comix** | 1.6.75 (106075) | Browse COMIX directly with its original filters and preferences | [JAR](https://github.com/xInsanityVoid/comix-extension/releases/download/v1.6.75/tachiyomi-en.comix-v1.6.75.jar) · [APK](https://github.com/xInsanityVoid/comix-extension/releases/download/v1.6.75/tachiyomi-en.comix-v1.6.75.apk) |

## Install in Tachimanga

1. Refresh your extension repository. If you already use this repository, keep the same URL.
2. If you use **Comix**, update it to **1.6.75**. If you still use Comix 1.6.72, update it before installing the separate ComicK extension.
3. Install or update **ComicK 1.6.7** from Extensions. It can run by itself. Refresh an existing series to update its details and tags.
4. For multiple translations, open a series and tap **Scanlators** under the chapter count. Include all groups and turn off **Priority** if it hides other versions. Check [Tachimanga's settings](https://tachimanga.app/docs/changelogs.html) for duplicate skipping during reading.

For a new repository, add this URL in your reader.

```text
https://raw.githubusercontent.com/xInsanityVoid/comix-extension/repo/index.pb
```

Both extensions use API 1.6 and the same signing key as earlier independent builds. [Comix release and checksums](https://github.com/xInsanityVoid/comix-extension/releases/tag/v1.6.75) · [ComicK release and checksums](https://github.com/xInsanityVoid/comix-extension/releases/tag/comick-v1.6.7) · [Repository descriptor](https://raw.githubusercontent.com/xInsanityVoid/comix-extension/repo/repo.json)

## Library and chapter choices

Comix keeps its existing source ID. The separate ComicK keeps the source ID and title paths from **ComicK (via COMIX)** in Comix 1.6.72. The obsolete **Comick Multi 1.4.62** has different source IDs. Use [source migration](https://tachimanga.app/help/guides/source-migration.html) for those library entries. Check the replacement title and reading progress before removing anything.

## COMIX Latest

Latest follows the **New** order under [COMIX Latest Updates](https://comix.li/). Each updated series appears once. The extension keeps your content rating, type, genre and demographic settings. To include all types, select every type in the Comix source settings.

COMIX can refresh the general and type-specific lists at different times. When you select a subset of types, the first page also checks the broader list. If it shows additional matching titles ahead of the first filtered title, Latest puts them at the top. The original page stays intact and repeat titles are removed when you scroll to the next page. If the extra check fails or the lists have no clear overlap, Latest keeps the filtered order. Updates can still lag until COMIX lists a title.

## COMIX library refreshes

Each extension opens at most two COMIX chapter lists at once. The extension starts its timeout when a title starts loading. If that page stalls or misses startup, the extension can retry once on the other COMIX mirror. For an interrupted full list, it checks the latest uploads and total before reusing recent progress. Verification prompts and explicit errors still need attention.

Keep **Faster chapter list fetching** enabled in Comix for routine updates. When your reader retains chapter links but loses the extension’s update information, Comix checks whether the saved uploads and the first page together account for the site’s total. If they don't, it continues through the archive. For a full check of older uploads, turn off this setting. New titles and large libraries can still take time.

## Browsing ComicK

**Latest** defaults to **New chapters (English)**. ComicK records both the time an upload was added and a separate time when a series advanced. The extension checks the English updates for that second timestamp. This filters out batches of old chapters, replacement scans and new translations of an existing chapter. It keeps decimal releases and updates grouped across multiple chapters. Each series appears once per scroll.

For example, ComicK listed an upload of chapter 44 of [Drug-Eating Genius Mage](https://comick.dev/comic/01-medicine-genius-wizard) long after the series reached 48. Another edition of 48 also appeared. Neither advanced the story, so neither should move it to the top of Latest.

Choose **ComicK → Settings → Latest order** to switch views.

- **New chapters (English)** shows advances reported by ComicK. First-page refreshes check again. ComicK groups uploads and caches results, so a release can take time to appear. Reading sites may carry different editions and dates.
- **All uploads (New)** follows [ComicK’s New feed](https://comick.dev/manga#view=%22new%22), including new versions of old chapters.
- **Hot** follows ComicK’s activity ranking. The **English updates only** setting applies to Hot and All uploads. All three views honor your content rating.

For the catalog’s series-level sort, use **Filter → Sort by → Latest chapter**.

ComicK uses `https://comick.dev` as its source address. The **Preferred COMIX mirror** setting only affects the COMIX reading site and has no effect on the catalog.

**Popular** uses [ComicK’s seven-day trending chart](https://comick.dev/top/trending?day=7) and keeps its ranking while you scroll. By default it shows safe, non-graphic entries, like the public chart. Turn off **Match ComicK’s public Popular chart** in the extension settings to use your content rating preference. The site and its API can update at different times.

**Filter** runs a catalog search. Leave the search field empty to browse by genre or use a title together with filters. Choose **Most followed** for the all-time list. You can select origin, demographic, status, translation, chapter count, release year, rating and more. Include or exclude genres, themes, formats and content labels separately. For community tags, try **Magic, -Time Travel** to find titles tagged Magic and exclude Time Travel.

**Title tags** appear below the description. For example, [Second Life](https://comick.dev/comic/idome-no-jinsei-musume-no-tame-ni-jukurendo-o-kiwamete-saikyou-ni-naru) has **Manga**, **Seinen**, **Action**, **Fantasy** and **Reincarnation**. Search for one of these labels in ComicK to browse matching series. The extension recognizes exact format, origin, demographic, genre, content and theme names. Use `title:Reincarnation` to search for those words in titles or `tag:Male Protagonist` for a community tag.

To combine the labels from Second Life, open **Filter**, select **Manga (Japan)** under **Origin**, **Seinen** under **Demographic**, **Action** and **Fantasy** under **Genre**, and **Reincarnation** under **Theme**. Use the **Tags** field for community tags.

The extension can save creators and tags even if a first lookup finds no readable release. Chapter-only checks skip the extra details request for existing chapters. An older entry with only the format label and no chapters can fetch details on its next retry.

## How ComicK finds chapters

[ComicK](https://comick.dev/about) supplies Popular, Latest, search, covers and title details. The release number in the description can be ahead of English translations. The extension looks for a matching series on each enabled site, fetches the English releases, and puts the available links in one chapter list.

| Reading site | Coverage |
| --- | --- |
| COMIX | English uploads, including multiple groups and revisions |
| KOMA Scans | Published chapters from matching series |
| MangaRead | English releases from matched titles and aliases |
| MangaDex | English chapters with hosted pages and scanlation group credits when available |
| Thunder Scans | Public chapters from the group’s own site |
| WEBTOON | Free English episodes of matching Originals |

Open **ComicK → Settings** and use the **Include** switches to choose reading sites. All six are enabled by default. To use the other five without COMIX, turn off **Include COMIX**. Refresh the series to apply the selection. Other Tachimanga extensions do not need to be installed. To search a site outside this list, use the app’s **Global Search** button.

For newly listed titles, COMIX sometimes has no release year or lists a different origin. ComicK checks shared tracker IDs first. Without a shared ID, a match across different formats requires two distinct names, including an original-language title. Ambiguous candidates and conflicting years without a shared ID are skipped.

The chapter name identifies its site. A label like **Chapter 77 · ManhwaFreak · MangaDex** tells you both the credited group and the reading site. Choosing that row opens that site's pages. Multiple sites may host the same translation. The extension keeps separate links so you can try another version when a site is unavailable. Release and episode numbering can differ between sites.

Reader checks run in parallel. The first load may take longer for large archives. When a site fails during a refresh, its saved releases are kept if another site returns chapters. Turn off **Faster COMIX refreshes** to request a full COMIX archive. The preferred mirror setting applies only to COMIX.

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

The Kotlin tests compile production code with host model stubs. For the optional live reader test, supply a directory of paired catalog and COMIX search captures to probeComicK with -PreaderCaptures=/path/to/captures. For an optional Latest replay, include the first two public ComicK update responses as `latest-1.json` and `latest-2.json`. Set COMICK_SKIP_COMIX=1 to test the other five providers independently. Optional tasks include `probeComicK` for live catalog pagination and covers, `probeImages` with `-PpagesFile=/path/to/chapter-payload.json` for image fallback, and `probeCovers` with `-PcoversFile=/path/to/browse.json` for representative covers.

The signing certificate has SHA-256 fingerprint `f3d9ad42724b8269e1f0b78339fafa150da8c436b811e17225ad9759260b7264`. Independently signed rebuilds have a different fingerprint.

This project is independent of Keiyoushi, COMIX, ComicK and KOMA Scans. The code derives from Keiyoushi under [Apache-2.0](LICENSE) and incorporates work from [PR #20223](https://github.com/keiyoushi/extensions-source/pull/20223). These changes were prepared and published with AI assistance.
