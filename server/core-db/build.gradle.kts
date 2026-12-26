plugins {
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    api(libs.exposed.core)
    api(libs.exposed.jdbc)
    implementation(libs.sqlite.jdbc)
    implementation(libs.postgresql)
    api(libs.hikaricp)
    implementation(libs.logback.classic)

    testImplementation(kotlin("test"))
}
