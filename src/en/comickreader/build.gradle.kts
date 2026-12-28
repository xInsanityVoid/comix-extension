import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "ComicK"
    versionCode = 7
    contentWarning = ContentWarning.MIXED
    libVersion = "1.6"

    source {
        id = 3988227398973477160L
        lang = "en"
        baseUrl = "https://comick.dev"
    }

    deeplink {
        host("comick.dev")
        path("/comic/..*")
    }
}
