#!/usr/bin/env bash
# JitPack cannot build arkon/FlexibleAdapter at the version this project pins
# (c8013533): its own build needs nu.studer:java-ordered-properties:1.0.1, which
# was removed from Maven Central, and no JitPack build of that tag produces an AAR.
# So CI builds the same commit here and installs it into the local Maven repository,
# which the init script adds to the project's repositories.
set -euo pipefail

VERSION="c8013533"
WORK="$(mktemp -d)"

git clone --quiet https://github.com/arkon/FlexibleAdapter.git "$WORK/src-repo"
git -C "$WORK/src-repo" checkout --quiet "$VERSION"

PROJECT="$WORK/project"
mkdir -p "$PROJECT"
cp -R "$WORK/src-repo/flexible-adapter/src" "$PROJECT/src"

cat > "$PROJECT/settings.gradle.kts" <<'EOF'
pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositories { google(); mavenCentral() }
}
rootProject.name = "flexible-adapter"
EOF

cat > "$PROJECT/gradle.properties" <<'EOF'
android.useAndroidX=true
org.gradle.jvmargs=-Xmx2g
EOF

cat > "$PROJECT/build.gradle.kts" <<EOF
plugins {
    id("com.android.library") version "8.9.1"
    id("maven-publish")
}

android {
    namespace = "eu.davidea.flexibleadapter"
    compileSdk = 35
    defaultConfig {
        minSdk = 21
        buildConfigField("String", "VERSION_NAME", "\\"$VERSION\\"")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    lint { abortOnError = false }
    buildFeatures { buildConfig = true }
}

dependencies {
    implementation("androidx.recyclerview:recyclerview:1.1.0")
}

afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("maven") {
                groupId = "com.github.arkon.FlexibleAdapter"
                artifactId = "flexible-adapter"
                version = "$VERSION"
                artifact(tasks.named("bundleReleaseAar"))
                pom.withXml {
                    val deps = asNode().appendNode("dependencies")
                    val dep = deps.appendNode("dependency")
                    dep.appendNode("groupId", "androidx.recyclerview")
                    dep.appendNode("artifactId", "recyclerview")
                    dep.appendNode("version", "1.1.0")
                    dep.appendNode("scope", "compile")
                }
            }
        }
    }
}
EOF

"$GITHUB_WORKSPACE/gradlew" -p "$PROJECT" --no-daemon --max-workers=2 publishToMavenLocal
