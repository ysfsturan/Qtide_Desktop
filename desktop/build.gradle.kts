import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

base {
    archivesName.set("qtide-desktop")
}

application {
    mainClass.set("com.qtide.desktop.MainKt")
    applicationName = "Qtide"
    applicationDefaultJvmArgs = listOf("-Dfile.encoding=UTF-8", "-Xmx512m")
}

dependencies {
    implementation(project(":core"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    // Native Windows look for the Swing control panel (dark/light, rounded controls).
    implementation(libs.flatlaf)
    // Windows DPAPI (CryptProtectData / CryptUnprotectData) for the encrypted secret store.
    implementation(libs.jna.platform)
    testImplementation(libs.junit)
}

// ---------------------------------------------------------------------------------------------
// Python bridge bundle
//
// Embeds the Apple Music (Hiro) and Amazon Music Python bridge sources from src/main/python
// (plus the stdio JSON bridge in src/main/resources/bridge) as classpath resources and unpacks
// them into %LOCALAPPDATA%\Qtide\cache\python-bundle at runtime.
// ---------------------------------------------------------------------------------------------
val pythonSourceDir = layout.projectDirectory.dir("src/main/python")
val pythonBridgeDir = layout.projectDirectory.dir("src/main/resources/bridge")
val pythonIndexFile = layout.buildDirectory.file("generated/python-bundle/python-index.txt")

val indexPythonBundle by tasks.registering {
    description = "Writes the list of bundled Python bridge files for runtime extraction."
    val sourceFiles = fileTree(pythonSourceDir) { exclude("**/__pycache__/**", "**/*.pyc") } +
        fileTree(pythonBridgeDir) { exclude("**/__pycache__/**", "**/*.pyc") }
    inputs.files(sourceFiles)
    outputs.file(pythonIndexFile)
    doLast {
        val entries = ArrayList<String>()
        for (root in listOf(pythonSourceDir.asFile, pythonBridgeDir.asFile)) {
            if (!root.isDirectory) continue
            root.walkTopDown()
                .filter { it.isFile }
                .filter { "__pycache__" !in it.invariantSeparatorsPath && !it.name.endsWith(".pyc") }
                .map { it.relativeTo(root).invariantSeparatorsPath }
                .forEach { entries += it }
        }
        val out = pythonIndexFile.get().asFile
        out.parentFile.mkdirs()
        out.writeText(entries.distinct().sorted().joinToString("\n"))
    }
}

tasks.processResources {
    dependsOn(indexPythonBundle)
    from(pythonSourceDir) {
        into("python")
        exclude("**/__pycache__/**", "**/*.pyc")
    }
    from(pythonBridgeDir) {
        into("python")
        exclude("**/__pycache__/**", "**/*.pyc")
    }
    from(layout.buildDirectory.dir("generated/python-bundle")) {
        into("python-bundle")
    }
}
