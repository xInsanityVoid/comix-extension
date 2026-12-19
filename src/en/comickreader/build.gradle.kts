import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "ComicK"
    versionCode = 1
    contentWarning = ContentWarning.MIXED
    libVersion = "1.6"

    source {
        id = 3988227398973477160L
        lang = "en"
        baseUrl {
            mirrors(
                "https://comix.li",
                "https://comix.ws",
            )
        }
    }

    deeplink {
        host("comick.dev")
        path("/comic/..*")
    }
}
