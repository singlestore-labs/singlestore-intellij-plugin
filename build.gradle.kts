plugins {
    id("org.jetbrains.kotlin.jvm") version "2.2.21"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

val ideVariant = providers.gradleProperty("ideVariant").getOrElse("legacy")
require(ideVariant in setOf("legacy", "modern")) { "ideVariant must be 'legacy' or 'modern'." }
val modern = ideVariant == "modern"
val releaseVersion = providers.gradleProperty("version").orNull?.takeIf { it != "unspecified" } ?: "0.1.0"

group = "com.singlestore.client"
version = if (modern) releaseVersion else "$releaseVersion-legacy"

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    implementation("com.singlestore:singlestore-jdbc-client:1.2.12")
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
    testRuntimeOnly("org.junit.vintage:junit-vintage-engine:5.11.4")

    intellijPlatform {
        if (modern) intellijIdea("2025.3.1") { useInstaller = false }
        else intellijIdeaCommunity("2024.3.6") { useInstaller = false }
        testFramework(org.jetbrains.intellij.platform.gradle.TestFrameworkType.Platform)
    }
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        freeCompilerArgs.add("-Xjvm-default=all")
    }
}

tasks {
    val generatePluginDescriptor by registering {
        val source = layout.projectDirectory.file("src/main/resources/META-INF/plugin.xml")
        val output = layout.buildDirectory.file("generated/pluginDescriptor/plugin.xml")
        val dependency = if (modern) "<depends>com.intellij.modules.jcef</depends>" else ""
        inputs.file(source)
        inputs.property("ideVariant", ideVariant)
        outputs.file(output)
        doLast {
            val marker = "<!-- JCEF dependency for modern IDEs -->"
            val descriptor = source.asFile.readText()
            check(descriptor.contains(marker)) { "JCEF dependency marker not found in plugin.xml" }
            output.get().asFile.apply {
                parentFile.mkdirs()
                writeText(descriptor.replace(marker, dependency))
            }
        }
    }

    patchPluginXml {
        inputFile = generatePluginDescriptor.map { layout.buildDirectory.file("generated/pluginDescriptor/plugin.xml").get() }
    }

    val generateVersionProperties by registering {
        val outputDir = layout.buildDirectory.dir("generated/resources")
        val pluginVersion = version.toString()
        inputs.property("pluginVersion", pluginVersion)
        outputs.dir(outputDir)
        doLast {
            val file = outputDir.get().file("version.properties").asFile
            file.parentFile.mkdirs()
            file.writeText("plugin.version=$pluginVersion\n")
        }
    }

    processResources {
        dependsOn(generateVersionProperties)
        from(generateVersionProperties.map { it.outputs.files })
    }

    runIde {
        if (project.hasProperty("debugPlugin")) {
            jvmArgs("-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=*:5005")
        }
    }

    test {
        useJUnitPlatform()
        if (project.hasProperty("jcefTest")) {
            javaLauncher = project.extensions.getByType<JavaToolchainService>().launcherFor {
                languageVersion = JavaLanguageVersion.of(21)
                vendor = JvmVendorSpec.JETBRAINS
            }
            jvmArgs("-Djava.awt.headless=false", "--add-modules=jcef")
        } else {
            jvmArgs("-Djava.awt.headless=true")
        }
    }
}

intellijPlatform {
    pluginConfiguration {
        id = "com.singlestore.client.plugin"
        name = "SingleStore SQL"
        version = project.version.toString()
        description = providers.fileContents(layout.projectDirectory.file("DESCRIPTION.html")).asText
        ideaVersion {
            sinceBuild = if (modern) "253.29346.138" else "243"
            untilBuild = if (modern) "263.*" else "253.28294.334"
        }
        vendor {
            name = "SingleStore Labs"
            url = "https://github.com/singlestore-labs"
            email = "singlestore-artifacts@singlestore.com"
        }
    }
    pluginVerification {
        ides {
            if (modern) {
                create("IU", "2025.3.1")
                create("IU", "2026.2")
                create("IU", "2026.3")
            } else {
                create("IC", "2024.3.6")
                create("IU", "2025.3")
            }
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
}
