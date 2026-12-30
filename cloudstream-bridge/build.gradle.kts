plugins {
    id("mihon.library")
    kotlin("android")
}

android {
    namespace = "eu.kanade.tachiyomi.cloudstream"

    defaultConfig {
        consumerProguardFiles("consumer-rules.pro")
    }
}

dependencies {
    implementation(projects.sourceApi)
    implementation(projects.core.common)
    implementation(libs.injekt)

    implementation(project.dependencies.platform(kotlinx.coroutines.bom))
    implementation(kotlinx.coroutines.core)
    implementation(kotlinx.coroutines.android)

    // CloudStream's own library, the artifact its extensions are compiled against. Aniyomi's
    // repositories already include JitPack, so this is the published Android build of it.
    implementation("com.github.recloudstream.cloudstream:library-android:4.8.0")

    // The library's POM lists its own dependencies as runtime, so they reach the app but not this
    // module's compile classpath, and its public API names their types. These are the ones its
    // signatures reach: compile-only here, and at runtime they come in with the artifact.
    compileOnly("org.jetbrains.kotlinx:atomicfu:0.33.0")
    compileOnly("com.github.Blatzar:NiceHttp:0.4.18")
    compileOnly("com.fasterxml.jackson.module:jackson-module-kotlin:2.13.1")
    compileOnly("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
    compileOnly("org.jetbrains.kotlinx:kotlinx-datetime:0.8.0")
    compileOnly("io.ktor:ktor-http:3.5.0")
    compileOnly("com.fleeksoft.ksoup:ksoup-android:0.2.6")
    compileOnly("org.mozilla:rhino:1.8.1")
}
