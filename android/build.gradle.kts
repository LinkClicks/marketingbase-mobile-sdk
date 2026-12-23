import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.plugins.signing.SigningExtension

buildscript {
    repositories {
        google()
        mavenCentral()
    }
    dependencies {
        classpath("com.android.tools.build:gradle:8.7.2")
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.1.20")
    }
}

apply(plugin = "com.android.library")
apply(plugin = "org.jetbrains.kotlin.android")
apply(plugin = "maven-publish")
apply(plugin = "signing")

// Published as app.marketingbase:sdk. Keep the version in step with Client.SDK_VERSION, the
// Swift package's tag and the API's app_sdk.SDK_VERSION. Releasing: README.md, "Releasing".
group = "app.marketingbase"
version = "0.2.0"

configure<com.android.build.gradle.LibraryExtension> {
    namespace = "app.marketingbase.sdk"
    compileSdk = 35
    defaultConfig {
        minSdk = 21
        consumerProguardFiles("consumer-rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

configure<org.jetbrains.kotlin.gradle.dsl.KotlinAndroidProjectExtension> {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_1_8) }
}

dependencies {
    "implementation"("org.jetbrains.kotlin:kotlin-stdlib:2.1.20")
    // Android ships org.json; the JVM unit tests need the real one.
    "testImplementation"("org.json:json:20250517")
    "testImplementation"("junit:junit:4.13.2")
}

// Maven Central requires a javadoc jar. The API is documented in README.md, which is what this
// one carries (Central accepts that), so the build needs no Dokka download.
val javadocJar = tasks.register<Jar>("javadocJar") {
    archiveClassifier.set("javadoc")
    from(file("README.md"))
}

val bundleRepo = layout.buildDirectory.dir("central-bundle/repo")

afterEvaluate {
    val publishing = extensions.getByType<PublishingExtension>()
    publishing.publications.create<MavenPublication>("release") {
        from(components["release"])
        groupId = "app.marketingbase"
        artifactId = "sdk"
        version = project.version.toString()
        artifact(javadocJar)
        pom {
            name.set("MarketingBase for Android")
            description.set("App analytics for MarketingBase: installs, active users, screens, conversions and the ad clicks that open your app.")
            url.set("https://github.com/LinkClicks/marketingbase-mobile-sdk")
            licenses {
                license {
                    name.set("MIT License")
                    url.set("https://opensource.org/licenses/MIT")
                }
            }
            developers {
                developer {
                    id.set("marketingbase")
                    name.set("Link Clicks Inc.")
                    url.set("https://www.marketingbase.app")
                }
            }
            scm {
                url.set("https://github.com/LinkClicks/marketingbase-mobile-sdk")
                connection.set("scm:git:https://github.com/LinkClicks/marketingbase-mobile-sdk.git")
                developerConnection.set("scm:git:ssh://git@github.com/LinkClicks/marketingbase-mobile-sdk.git")
            }
        }
    }
    // A folder laid out as a Maven repository; centralBundle zips it for the Central Portal.
    publishing.repositories.maven {
        name = "centralBundle"
        url = uri(bundleRepo)
    }

    // Two ways to sign, neither keeping the key in this repo (README.md, "Releasing"):
    //  - gpg signs: -Psigning.gnupg.keyName=<KEY_ID>. gpg asks for the passphrase itself.
    //  - Gradle signs: signingInMemoryKey / signingInMemoryKeyPassword, from the environment as
    //    ORG_GRADLE_PROJECT_signingInMemoryKey / ORG_GRADLE_PROJECT_signingInMemoryKeyPassword.
    val gpgKeyName = providers.gradleProperty("signing.gnupg.keyName").orNull
    val signingKey = providers.gradleProperty("signingInMemoryKey").orNull
    if (gpgKeyName != null) {
        extensions.getByType<SigningExtension>().apply {
            useGpgCmd()
            sign(publishing.publications["release"])
        }
    } else if (signingKey != null) {
        // An empty key means the gpg export in the same command failed (no passphrase given);
        // Gradle's own message for that is only "Could not read PGP secret key".
        if (signingKey.isBlank()) {
            throw GradleException(
                "signingInMemoryKey is empty: the gpg --export-secret-keys that should fill it printed nothing. " +
                    "Run it again and enter the passphrase, or sign with gpg instead: -Psigning.gnupg.keyName=<KEY_ID>."
            )
        }
        extensions.getByType<SigningExtension>().apply {
            useInMemoryPgpKeys(signingKey, providers.gradleProperty("signingInMemoryKeyPassword").orNull ?: "")
            sign(publishing.publications["release"])
        }
    }
}

val cleanBundleRepo = tasks.register<Delete>("cleanCentralBundleRepo") {
    delete(bundleRepo)
}

// ./gradlew centralBundle → build/central-bundle/marketingbase-android-<version>.zip, for
// central.sonatype.com → Publish Component. Refuses to build unsigned: Central rejects it.
tasks.register<Zip>("centralBundle") {
    description = "Zips the signed release for the Maven Central Portal."
    dependsOn(cleanBundleRepo, "publishReleasePublicationToCentralBundleRepository")
    doFirst {
        if (!providers.gradleProperty("signingInMemoryKey").isPresent &&
            !providers.gradleProperty("signing.gnupg.keyName").isPresent &&
            !providers.gradleProperty("allowUnsigned").isPresent
        ) {
            throw GradleException(
                "Not signed: pass -Psigning.gnupg.keyName=<KEY_ID> (see README.md, Releasing); Central rejects unsigned files."
            )
        }
    }
    from(bundleRepo)
    // Central builds its own metadata; a bundle's maven-metadata files are not wanted.
    exclude("**/maven-metadata*")
    archiveFileName.set("marketingbase-android-${project.version}.zip")
    destinationDirectory.set(layout.buildDirectory.dir("central-bundle"))
}
afterEvaluate {
    tasks.named("publishReleasePublicationToCentralBundleRepository") { mustRunAfter(cleanBundleRepo) }
}
