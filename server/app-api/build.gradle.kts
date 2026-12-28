plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.shadow)
    application
}

application {
    mainClass.set("com.onlinereader.api.ApplicationKt")
}

// Dev flag applies strictly to :app-api:run (never baked into production shadowJar/startScripts).
val isKtorDevMode = providers.gradleProperty("dev")
    .map { it.isBlank() || it.equals("true", ignoreCase = true) }
    .orElse(
        providers.environmentVariable("KTOR_DEVELOPMENT")
            .map { it.equals("true", ignoreCase = true) },
    )
    .getOrElse(false)

tasks.named<JavaExec>("run") {
    val args = mutableListOf(
        "--enable-native-access=ALL-UNNAMED",
        "-XX:+UseCompactObjectHeaders",
        "-XX:+UseG1GC",
        "-Xmx512m",
    )
    if (isKtorDevMode) {
        args.add("-Dio.ktor.development=true")
    }
    jvmArgs(args)
}

dependencies {
    implementation(project(":core-db"))
    implementation(project(":core-source"))
    implementation(project(":core-crawler"))
    implementation(project(":core-cache"))
    implementation(project(":core-localbook"))

    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.ktor.server.status.pages)
    implementation(libs.ktor.server.cors)
    implementation(libs.ktor.server.forwarded.header)
    implementation(libs.ktor.server.sse)
    implementation(libs.ktor.server.call.logging)
    implementation(libs.ktor.server.partial.content)
    implementation(libs.ktor.server.auto.head.response)
    implementation(libs.bcrypt)
    implementation(libs.caffeine)
    implementation(libs.logback.classic)

    testImplementation(kotlin("test"))
    testImplementation(libs.ktor.server.test.host)
}

tasks.named<com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar>("shadowJar") {
    archiveBaseName.set("online-reader-server")
    archiveClassifier.set("all")
    archiveVersion.set("")
    duplicatesStrategy = DuplicatesStrategy.INCLUDE
    mergeServiceFiles()
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
    filesMatching(listOf("META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/DEPENDENCIES*")) {
        duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    }
}
