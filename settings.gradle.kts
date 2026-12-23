// Maven Central, CI'da istek sınırına (429) takılıp derlemeyi ve sürüm yayınını koddan
// bağımsız düşürüyordu. Önce Google'ın resmî Central aynasına sorulur; aynada
// bulunmayan sürüm Central'dan gelir.
pluginManagement {
    repositories {
        google()
        maven("https://maven-central.storage-download.googleapis.com/maven2") { name = "CentralMirror" }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven("https://maven-central.storage-download.googleapis.com/maven2") { name = "CentralMirror" }
        mavenCentral()
    }
}

rootProject.name = "DPI Bypass"
include(":app")
