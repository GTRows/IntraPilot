// Modified by the IntraPilot contributors.

import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.jetbrains.changelog.Changelog
import org.jetbrains.changelog.markdownToHTML
import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.intellij.platform.gradle.tasks.RunIdeTask
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
import java.io.FileInputStream
import java.util.*

val localPropertiesFile = file("local.properties")
val env = environment("env").getOrNull()

fun loadProperties(filename: String): Properties = Properties().apply {
    load(FileInputStream(filename))
}

val localProperties: Properties? = if (localPropertiesFile.exists()) {
    loadProperties("local.properties")
} else {
    null
}

val customIdePath: String? = localProperties?.getProperty("customIdePath")
val validationIdePath = providers.gradleProperty("validationIdePath").orNull

fun properties(key: String): Provider<String> {
    if ("win-arm64" == env) {
        val property = loadProperties("gradle-win-arm64.properties").getProperty(key)
            ?: return providers.gradleProperty(key)
        return providers.provider { property }
    }
    return providers.gradleProperty(key)
}

fun environment(key: String) = providers.environmentVariable(key)

plugins {
    id("proxyai.java-conventions")
    id("org.jetbrains.intellij.platform")
    alias(libs.plugins.changelog)
    alias(libs.plugins.kotlin.serialization)
}

group = properties("pluginGroup").get()
version = properties("pluginVersion").get() + "-" + properties("pluginSinceBuild").get()

kotlin {
    if (properties("pluginSinceBuild").get().startsWith("252.")) {
        compilerOptions.apiVersion.set(KotlinVersion.KOTLIN_2_2)
    }
}

sourceSets.named("main") {
    java.exclude("ee/carlrobert/codegpt/CodeGPTPlugin.java")
}

repositories {
    mavenCentral()
    gradlePluginPortal()

    intellijPlatform {
        defaultRepositories()
    }
}

changelog {
    groups.empty()
    repositoryUrl.set(properties("pluginRepositoryUrl"))
}

dependencies {
    intellijPlatform {
        if (validationIdePath != null) {
            local(validationIdePath)
            jetbrainsRuntimeLocal("$validationIdePath/jbr")
            javaCompiler("261.22158.277")
        } else {
            intellijIdea(properties("platformVersion"))
        }

        bundledPlugin("com.intellij.java")
        bundledPlugin("org.jetbrains.kotlin")
        bundledPlugin("Git4Idea")

        testFramework(TestFrameworkType.Platform)
        testFramework(TestFrameworkType.JUnit5)
    }

    // Optional module APIs come from the local Ultimate SDK, never from the distribution.
    val nativeSdk = providers.gradleProperty("intrapilotNativeSdk")
        .orElse(providers.environmentVariable("INTRAPILOT_NATIVE_SDK"))
        .orElse(providers.provider { customIdePath ?: validationIdePath })
    compileOnly(files(nativeSdk.map { sdk ->
        fileTree("$sdk/plugins") {
            include("terminal/lib/*.jar", "terminal/lib/modules/*.jar",
                "DatabaseTools/lib/*.jar", "DatabaseTools/lib/modules/*.jar",
                "maven*/lib/*.jar", "maven*/lib/modules/*.jar")
        }
    }))
    tasks.named("compileKotlin") {
        doFirst {
            check(nativeSdk.orNull?.let { file("$it/plugins/DatabaseTools/lib").isDirectory } == true) {
                "Set intrapilotNativeSdk to a local IntelliJ IDEA Ultimate 2026.3.2 SDK (Contents on macOS)."
            }
        }
    }

    implementation(project(":proxyai-treesitter"))

    implementation(platform(libs.slf4j.bom))
    implementation(platform(libs.jackson.bom))

    implementation(libs.jackson.datatype.jdk8)
    implementation(libs.jackson.datatype.jsr310)
    implementation(libs.jackson.module.kotlin)
    implementation("io.ktor:ktor-client-apache5-jvm:3.2.2")


    implementation(libs.flexmark.all) {
        // vulnerable transitive dependency
        exclude(group = "org.jsoup", module = "jsoup")
        exclude(group = "com.vladsch.flexmark", module = "flexmark-pdf-converter")
    }
    listOf("agents-core","agents-ext","agents-features-event-handler","agents-features-snapshot","agents-features-tokenizer","agents-features-memory","prompt-executor-openai-client","prompt-executor-openai-client-base").forEach { module ->
        implementation("ai.koog:$module:${libs.versions.koog.get()}")
    }

    implementation(libs.koog.serialization.jackson)
    implementation(libs.jsoup)
    implementation("org.apache.pdfbox:pdfbox:3.0.8")
    implementation(libs.commons.text)
    implementation(libs.jtokkit)



    testImplementation(libs.junit4)
    testImplementation(kotlin("test"))
}



intellijPlatform {
    instrumentCode = true
    buildSearchableOptions = false

    pluginConfiguration {
        name = properties("pluginName")
        version = properties("pluginVersion").get() + "-" + properties("pluginSinceBuild").get()

        description =
            providers.fileContents(layout.projectDirectory.file("DESCRIPTION.md")).asText.map {
                val start = "<!-- Plugin description -->"
                val end = "<!-- Plugin description end -->"

                with(it.lines()) {
                    if (!containsAll(listOf(start, end))) {
                        throw GradleException("Plugin description section not found in DESCRIPTION.md:\n$start ... $end")
                    }
                    subList(indexOf(start) + 1, indexOf(end)).joinToString("\n")
                        .let(::markdownToHTML)
                }
            }

        val changelog = project.changelog // local variable for configuration cache compatibility
        // Get the latest available change notes from the changelog file
        changeNotes = properties("pluginVersion").map { pluginVersion ->
            with(changelog) {
                renderItem(
                    (getOrNull(pluginVersion) ?: getUnreleased())
                        .withHeader(false)
                        .withEmptySections(false),
                    Changelog.OutputType.HTML,
                )
            }
        }

        ideaVersion {
            sinceBuild = properties("pluginSinceBuild")
            untilBuild = properties("pluginUntilBuild")
        }
    }

    pluginVerification {
        ides {
            recommended()
        }
    }

    signing {
        certificateChain = System.getenv("CERTIFICATE_CHAIN")
        privateKey = System.getenv("PRIVATE_KEY")
        password = System.getenv("PRIVATE_KEY_PASSWORD")
    }

    publishing {
        token = System.getenv("PUBLISH_TOKEN")
        channels = listOf("stable")
    }
}

/**
- * Task to run a custom IntelliJ IDEA sandbox.
- *
- * This task launches a custom IntelliJ IDEA installation using the path specified in the
- * 'customIdePath' property from local.properties.
- *
- * IMPORTANT:
- * - On macOS, the path must include the 'Contents' directory (e.g., /Applications/IntelliJ IDEA.app/Contents).
- * - For Windows or Linux, specify the appropriate path to the IntelliJ IDEA installation.
- *
- * Usage:
- *   ./gradlew runCustomIde
- */
if (customIdePath != null) {
    tasks.register<RunIdeTask>("runCustomIde") {
        group = "intellij"
        description = "Start custom idea sandbox"
        sandboxDirectory = file(customIdePath)
        environment("ENVIRONMENT", "LOCAL")
    }
}

tasks {
    processResources {
        from(files("LICENSE", "NOTICE")) {
            into("META-INF")
        }
        doLast {
            val sourceOnlyNotice = "Modified by the IntraPilot contributors."
            val markedPrompts = listOf(
                "prompts/agent/openai.txt",
                "prompts/core/prompt-enhancer.txt",
                "prompts/hooks/hook-generator.txt",
            )
            for (path in markedPrompts) {
                val output = destinationDir.resolve(path)
                val text = output.readBytes()
                val lineEnd = text.indexOf('\n'.code.toByte())
                check(lineEnd >= 0 && text.decodeToString(0, lineEnd).removeSuffix("\r") == sourceOnlyNotice) {
                    "Missing source change notice in $path"
                }
                output.writeBytes(text.copyOfRange(lineEnd + 1, text.size))
            }
        }
    }

    wrapper {
        gradleVersion = properties("gradleVersion").get()
    }



    runIde {
        environment("ENVIRONMENT", "LOCAL")
    }

    buildPlugin {
        dependsOn("prepareSandbox")
    }

    publishPlugin {
        dependsOn("patchChangelog")
    }

    test {
        exclude("**/testsupport/*")
        testLogging {
            events("started", "passed", "skipped", "failed")
            exceptionFormat = TestExceptionFormat.FULL
            showStandardStreams = true
        }
    }
}



configurations.configureEach {
    if (name in setOf("runtimeClasspath", "testRuntimeClasspath")) {
        listOf("kotlin-stdlib", "kotlin-stdlib-common", "kotlin-stdlib-jdk7", "kotlin-stdlib-jdk8").forEach { module ->
            exclude(group = "org.jetbrains.kotlin", module = module)
        }
        listOf("kotlinx-coroutines-core", "kotlinx-coroutines-core-jvm", "kotlinx-coroutines-slf4j", "kotlinx-coroutines-slf4j-jvm").forEach { module ->
            exclude(group = "org.jetbrains.kotlinx", module = module)
        }
        exclude(group = "org.slf4j", module = "slf4j-api")
    }
    listOf("anthropic","bedrock","dashscope","deepseek","google","mistralai","ollama","openrouter").forEach { provider ->
        exclude(group="ai.koog",module="prompt-executor-$provider-client")
        exclude(group="ai.koog",module="prompt-executor-$provider-client-jvm")
    }
    listOf("agents-mcp","agents-mcp-metadata","agents-features-opentelemetry","agents-features-trace","prompt-cache-redis","rag-vector","embeddings-llm").forEach { module ->
        exclude(group="ai.koog",module=module)
        exclude(group="ai.koog",module="$module-jvm")
    }
    exclude(group="com.agentclientprotocol")
    exclude(group="io.modelcontextprotocol.sdk")
    exclude(group="com.rudderstack.sdk.java.analytics")
}

tasks.buildSearchableOptions { enabled = false }
