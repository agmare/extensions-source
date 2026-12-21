import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Mangariom"
    libVersion = "1.6"
    versionCode = 6

    source {
        name = "Mangariom"
        baseUrl = "https://mangariom.top"
        lang = "fa"
        contentWarning = ContentWarning.SAFE
    }
}
