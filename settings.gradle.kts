pluginManagement {
    resolutionStrategy.eachPlugin {
        if (requested.id.id.startsWith("org.jetbrains.kotlin.") && requested.id.id != "org.jetbrains.kotlin.plugin.compose") {
            useModule("org.jetbrains.kotlin:kotlin-gradle-plugin:${requested.version}")
        }
    }
    repositories {
        mavenCentral()
        val mirror = providers.environmentVariable("TARAZ_GOOGLE_MAVEN_MIRROR").orNull
        if (mirror == null) google()
        else maven(mirror) { content {
            includeGroupByRegex("com\\.android(\\..*)?")
            includeGroupByRegex("androidx(\\..*)?")
            includeGroup("com.google.testing.platform")
        } }
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
        val mirror = providers.environmentVariable("TARAZ_GOOGLE_MAVEN_MIRROR").orNull
        if (mirror == null) google()
        else maven(mirror) { content {
            includeGroupByRegex("com\\.android(\\..*)?")
            includeGroupByRegex("androidx(\\..*)?")
            includeGroupByRegex("com\\.google(\\..*)?")
        } }
    }
}
rootProject.name = "TarazHamrah"
include(":app")
