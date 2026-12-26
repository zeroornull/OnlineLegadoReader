plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(libs.kotlinx.serialization.json)
    implementation(libs.rhino)
    implementation(libs.jsoup)
    implementation(libs.caffeine)

    testImplementation(kotlin("test"))
}
