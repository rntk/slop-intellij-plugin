import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.intellij.platform.gradle.models.ProductRelease
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    id("org.jetbrains.kotlin.jvm") version "2.4.20"
    id("org.jetbrains.intellij.platform") version "2.20.1"
    id("org.jlleitschuh.gradle.ktlint") version "14.2.0"
    id("org.jetbrains.kotlinx.kover") version "0.9.11"
}

group = "dev.insight"
version = "0.1.0"

repositories {
    mavenCentral()
    intellijPlatform { defaultRepositories() }
}

dependencies {
    intellijPlatform {
        // Ultimate is required to compile against Go and JavaScript/TypeScript (both need
        // com.intellij.modules.ultimate). Every language dependency is optional at runtime,
        // so the artifact still installs in Community, PyCharm, GoLand, WebStorm, etc.
        intellijIdeaUltimate("2025.2.4")
        // Optional language support for the call graph (see META-INF/dev.insight.workbench-call-graph-*.xml).
        bundledPlugins("com.intellij.java", "org.jetbrains.kotlin", "JavaScript")
        // PythonCore requires TOML; without it the Python plugin does not load in tests.
        testBundledPlugin("org.toml.lang")
        // Optional: comparing the working tree with a named Git revision (see META-INF/dev.insight.workbench-diff-git.xml).
        bundledPlugin("Git4Idea")
        // Marketplace plugins matching the target build (IU-252.27397.103).
        plugins("PythonCore:252.27397.103", "org.jetbrains.plugins.go:252.27397.103")
        plugins("com.jetbrains.rust:252.27397.133")
        testFramework(TestFrameworkType.Platform)
        testFramework(TestFrameworkType.Plugin.Java)
    }
    testImplementation("junit:junit:4.13.2")
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
        apiVersion.set(KotlinVersion.KOTLIN_2_1)
        languageVersion.set(KotlinVersion.KOTLIN_2_1)
    }
}

kover {
    currentProject {
        instrumentation {
            // IntelliJ Platform tests also load SDK and bundled plugin classes.
            includedClasses.add("dev.insight.*")
        }
    }
}

// CVE-2026-114938 workaround for tasks that can launch the SDK's older bundled JBR.
val disableBase64Intrinsics = "-XX:-UseBASE64Intrinsics"
tasks.withType<Test>().configureEach {
    jvmArgs(disableBase64Intrinsics)
    // PackageLayeringTest reads the main sources, so an edit that leaves the classes unchanged must rerun it.
    inputs.dir("src/main/kotlin").withPathSensitivity(PathSensitivity.RELATIVE)
    // Live tests require external servers; exclude them unless INSIGHT_LIVE=1.
    if (System.getenv("INSIGHT_LIVE") != "1") exclude("**/*LiveTest.class")
}
tasks.withType<JavaExec>().configureEach {
    jvmArgs(disableBase64Intrinsics)
}

// Packaging fails on style violations; `./build.sh format` fixes most of them.
tasks.named("buildPlugin") {
    dependsOn("ktlintCheck")
}

intellijPlatform {
    pluginConfiguration {
        ideaVersion {
            // Build against the oldest supported platform (2025.2, Java 21).
            // Leave the upper bound open so Marketplace can restrict incompatible releases.
            sinceBuild = "252"
            untilBuild = provider { null }
        }
    }
    signing {
        certificateChain = providers.environmentVariable("CERTIFICATE_CHAIN")
        privateKey = providers.environmentVariable("PRIVATE_KEY")
        password = providers.environmentVariable("PRIVATE_KEY_PASSWORD")
    }
    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
    }
    pluginVerification {
        ides {
            current()
            // IntelliJ IDEA uses the unified product type starting with the 253 branch.
            select {
                types = listOf(IntelliJPlatformType.IntellijIdea)
                channels = listOf(ProductRelease.Channel.RELEASE)
                sinceBuild = "253"
            }
            // Exercise the plugin in IDEs without the bundled Java and Kotlin plugins.
            latest {
                types = listOf(IntelliJPlatformType.WebStorm)
                channels = listOf(ProductRelease.Channel.RELEASE)
            }
            create(IntelliJPlatformType.PyCharm, "2026.3.0.2")
        }
    }
}
