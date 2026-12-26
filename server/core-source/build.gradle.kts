plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(libs.kotlinx.serialization.json)
    implementation(libs.rhino)
    implementation(libs.jsoup)
    implementation(libs.caffeine)
    implementation(libs.juniversalchardet)
    implementation("cn.wanghaomiao:JsoupXpath:2.5.3") {
        exclude(group = "org.jsoup", module = "jsoup")
    }
    implementation("com.jayway.jsonpath:json-path:2.9.0")

    testImplementation(kotlin("test"))
}
