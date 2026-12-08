import org.jetbrains.changelog.Changelog
import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask.FailureLevel
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.jvm") version "2.5.0"
    id("org.jetbrains.intellij.platform") version "2.20.1"
    id("org.jetbrains.changelog") version "2.5.0"
}

group = providers.gradleProperty("pluginGroup").get()
version = providers.gradleProperty("pluginVersion").get()

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

// Optional, never committed: point to an installed PyCharm to skip the download, e.g. in
// ~/.gradle/gradle.properties (pycharmPath=...) or with the PYCHARM_PATH environment variable.
val localPycharm = providers.gradleProperty("pycharmPath").orElse(providers.environmentVariable("PYCHARM_PATH"))

dependencies {
    intellijPlatform {
        if (localPycharm.isPresent) local(localPycharm)
        else pycharm(providers.gradleProperty("platformVersion"))
        bundledPlugin("org.intellij.plugins.markdown")
        bundledPlugin("com.intellij.modules.jcef")
        testFramework(TestFrameworkType.Platform)
        testBundledPlugin("PythonCore")
        pluginVerifier()
    }
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.opentest4j:opentest4j:1.3.0")
}

// The 2026.3 platform needs Java 25 (any vendor; PyCharm's bundled JBR works too).
kotlin {
    jvmToolchain(25)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_25)
    }
}

intellijPlatform {
    instrumentCode = false
    buildSearchableOptions = false
    pluginConfiguration {
        id = providers.gradleProperty("pluginGroup")
        name = providers.gradleProperty("pluginName")
        version = providers.gradleProperty("pluginVersion")
        // "What's New" in Settings | Plugins: the section of the current version in CHANGELOG.md
        changeNotes = providers.gradleProperty("pluginVersion").map { pluginVersion ->
            with(changelog) {
                renderItem(
                    (getOrNull(pluginVersion) ?: getUnreleased()).withHeader(false).withEmptySections(false),
                    Changelog.OutputType.HTML,
                )
            }
        }
        ideaVersion {
            sinceBuild = providers.gradleProperty("pluginSinceBuild")
            untilBuild = providers.gradleProperty("pluginUntilBuild")
        }
    }
    // Author signature (signPlugin) and JetBrains Marketplace upload (publishPlugin). The secrets come only from
    // environment variables (GitHub Actions secrets in CI), never from files in the repository:
    //   CERTIFICATE_CHAIN     content of chain.crt (PEM)
    //   PRIVATE_KEY           content of the encrypted private key (PEM)
    //   PRIVATE_KEY_PASSWORD  its password
    //   PUBLISH_TOKEN         JetBrains Marketplace token
    signing {
        certificateChain = providers.environmentVariable("CERTIFICATE_CHAIN")
        privateKey = providers.environmentVariable("PRIVATE_KEY")
        password = providers.environmentVariable("PRIVATE_KEY_PASSWORD")
    }
    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
    }
    pluginVerification {
        failureLevel = listOf(
            FailureLevel.COMPATIBILITY_PROBLEMS,
            FailureLevel.INVALID_PLUGIN,
            FailureLevel.MISSING_DEPENDENCIES,
        )
        ides {
            // both ends of the declared since/until range
            providers.gradleProperty("verifierPycharmVersions").get().split(',').map { it.trim() }.filter { it.isNotEmpty() }
                .forEach { create(IntelliJPlatformType.PyCharm, it) }
        }
    }
}

// verifyPluginSignature checks the ZIP produced by signPlugin
tasks.verifyPluginSignature {
    dependsOn(tasks.signPlugin)
}

changelog {
    groups.set(listOf("Added", "Changed", "Fixed", "Removed"))
    repositoryUrl.set("https://github.com/mmarcinmichal/pycharm-qmd")
}

tasks.test {
    // optional interpreter with plotly for the Plotly test (CI sets it)
    providers.environmentVariable("QMD_TEST_PYTHON").orNull?.let { environment("QMD_TEST_PYTHON", it) }
}
