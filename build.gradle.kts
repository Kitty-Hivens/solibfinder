plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-library`
    alias(libs.plugins.mavenPublish)
    // Declared so the `signing { }` accessor below resolves. The publish plugin
    // applies signing itself.
    `signing`
}

group = "dev.hivens"
version = providers.gradleProperty("appVersion").getOrElse("0.0.0-SNAPSHOT")

java {
    sourceCompatibility = JavaVersion.toVersion(libs.versions.javaTarget.get())
    targetCompatibility = JavaVersion.toVersion(libs.versions.javaTarget.get())
}

kotlin {
    explicitApi()
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.fromTarget(libs.versions.javaTarget.get()))
        freeCompilerArgs.add("-jvm-default=enable")
    }
}

dependencies {
    // Only the API, consumers bring their own backend.
    api(libs.slf4j.api)

    testImplementation(platform("org.junit:junit-bom:${libs.versions.junit.get()}"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testRuntimeOnly(libs.slf4j.simple)
    testImplementation(libs.kotest.assertions)
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
    }
    // The tests open libraries through SymbolLookup, which is restricted.
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

// LiveCheck on a JDK given with -PcheckJava=/path/to/bin/java, with libdbus
// wherever that environment has it. CI runs it the way NixOS looks, see ci.yml.
tasks.register<JavaExec>("liveCheck") {
    group = "verification"
    description = "Open libdbus through SoLibFinder on the JDK given with -PcheckJava."
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("dev.hivens.solibfinder.LiveCheckKt")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    systemProperty("org.slf4j.simpleLogger.defaultLogLevel", "debug")
    val checkJava = providers.gradleProperty("checkJava")
    if (checkJava.isPresent) setExecutable(checkJava.get())
    if (providers.gradleProperty("expectUnknownName").isPresent) args("--expect-unknown-name")
    providers.gradleProperty("expectFrom").orNull?.let { args("--expect-from", it) }
}

tasks.withType<Jar>().configureEach {
    manifest {
        attributes(
            // Pinned, so a packager renaming the jar does not rename the
            // module that --enable-native-access has to name.
            "Automatic-Module-Name" to "solibfinder",
            "Implementation-Title" to "solibfinder",
            "Implementation-Version" to project.version,
            "Implementation-Vendor" to "Kitty-Hivens",
        )
    }
}

mavenPublishing {
    publishToMavenCentral(automaticRelease = true)
    signAllPublications()
    coordinates("dev.hivens", "solibfinder", project.version.toString())
    pom {
        name.set("solibfinder")
        description.set("Find and open system shared libraries by soname from the JVM, also where dlopen by name finds nothing, such as NixOS.")
        url.set("https://github.com/Kitty-Hivens/solibfinder")
        licenses {
            license {
                name.set("Apache-2.0")
                url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
            }
        }
        developers {
            developer {
                id.set("kitty-hivens")
                name.set("Kitty-Hivens")
            }
        }
        scm {
            url.set("https://github.com/Kitty-Hivens/solibfinder")
            connection.set("scm:git:https://github.com/Kitty-Hivens/solibfinder.git")
        }
    }
}

// Central takes 9.9.9-TEST like any release, and a version there can never be
// withdrawn, so the placeholder is refused before anything is sent.
tasks.withType<PublishToMavenRepository>().configureEach {
    val version = project.version.toString()
    doFirst {
        if ((this as PublishToMavenRepository).repository.name == "mavenCentral" && version.endsWith("-TEST")) {
            throw GradleException("appVersion $version is the local placeholder. Publish a release with -PappVersion=X.Y.Z")
        }
    }
}

signing {
    // A workstation signs through the gpg keyring, CI with the in-memory key
    // the publish plugin reads.
    if (!providers.gradleProperty("signingInMemoryKey").isPresent &&
        System.getenv("ORG_GRADLE_PROJECT_signingInMemoryKey") == null
    ) {
        useGpgCmd()
    }
}
