package dev.antigravity.mobile.terminal.runtime

import com.google.common.truth.Truth.assertThat
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ModuleRunnerTest {
    @get:Rule val tempFolder = TemporaryFolder()

    @Test
    fun `discovers gradle submodules, node scripts, cargo crates, go mod, and active file`() {
        val root = tempFolder.newFolder("polyglot_ws")
        File(root, "settings.gradle.kts").writeText("""include(":app", ":core-lib")""")
        File(root, "gradlew").writeText("#!/bin/sh\n")
        File(root, "package.json").writeText("""{"name":"web","scripts":{"dev":"vite","build":"vite build"}}""")
        File(root, "Cargo.toml").writeText("""[package]\nname="cli"\n[[bin]]\nname="mybin"""")
        File(root, "go.mod").writeText("module example.com/demo\n")
        val pyFile = File(root, "script.py").apply { writeText("print('ok')") }

        val targets = ModuleRunner.discoverTargets(root, activeFile = pyFile)
        val ids = targets.map { it.id }

        assertThat(ids).contains("file:${pyFile.absolutePath}")
        assertThat(ids).contains("gradle:test::app")
        assertThat(ids).contains("gradle:build::core-lib")
        assertThat(ids).contains("node:.:dev")
        assertThat(ids).contains("cargo:bin:.:mybin")
        assertThat(ids).contains("go:run:.")
    }
}
