plugins {
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    api(libs.okhttp)
    api(libs.kotlinx.coroutines.core)
    implementation(libs.caffeine)

    testImplementation(kotlin("test"))
}
