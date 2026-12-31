package dev.algospider.agent.workspace

import com.google.common.truth.Truth.assertThat
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalStoragePathsTest {

    @get:Rule val tempFolder = TemporaryFolder()

    @Test
    fun classifyStorageTier_distinguishesPrivateSharedRestrictedAndRemovable() {
        val privateRoot = "/data/user/0/dev.algospider.agent.debug/files"

        assertThat(LocalStoragePaths.classifyStorageTier("$privateRoot/workspaces/demo", privateRoot))
            .isEqualTo(StorageTier.APP_PRIVATE_POSIX)
        assertThat(LocalStoragePaths.classifyStorageTier("/data/data/dev.algospider.agent/files/local"))
            .isEqualTo(StorageTier.APP_PRIVATE_POSIX)

        assertThat(LocalStoragePaths.classifyStorageTier("/sdcard/Projects/app", privateRoot))
            .isEqualTo(StorageTier.FUSE_SHARED_STORAGE)
        assertThat(LocalStoragePaths.classifyStorageTier("/storage/emulated/0/Download", privateRoot))
            .isEqualTo(StorageTier.FUSE_SHARED_STORAGE)
        assertThat(LocalStoragePaths.classifyStorageTier("/storage/self/primary/repo", privateRoot))
            .isEqualTo(StorageTier.FUSE_SHARED_STORAGE)

        assertThat(LocalStoragePaths.classifyStorageTier("/storage/emulated/0/Android/data/com.foo", privateRoot))
            .isEqualTo(StorageTier.RESTRICTED_ANDROID_DATA)
        assertThat(LocalStoragePaths.classifyStorageTier("/sdcard/Android/obb/com.bar", privateRoot))
            .isEqualTo(StorageTier.RESTRICTED_ANDROID_DATA)

        assertThat(LocalStoragePaths.classifyStorageTier("/storage/ABCD-1234/Work", privateRoot))
            .isEqualTo(StorageTier.REMOVABLE_VOLUME)
    }

    @Test
    fun isSharedNoexecPath_blocksExecOnFuseAndAllowsPrivatePosix() {
        val privateRoot = "/data/user/0/dev.algospider.agent.debug/files"
        assertThat(LocalStoragePaths.isSharedNoexecPath("$privateRoot/workspaces/demo", privateRoot)).isFalse()
        assertThat(LocalStoragePaths.isSharedNoexecPath("/storage/emulated/0/Projects/app", privateRoot)).isTrue()
        assertThat(LocalStoragePaths.isSharedNoexecPath("/sdcard/Download/repo", privateRoot)).isTrue()
        assertThat(LocalStoragePaths.isSharedNoexecPath("/storage/1234-ABCD/repo", privateRoot)).isTrue()
    }

    @Test
    fun resolveDocumentId_mapsPrimaryAndExternalVolumes() {
        val primary = "/storage/emulated/0"
        assertThat(LocalStoragePaths.resolveDocumentId("primary", primary)).isEqualTo("/storage/emulated/0")
        assertThat(LocalStoragePaths.resolveDocumentId("primary:Projects/demo", primary))
            .isEqualTo("/storage/emulated/0/Projects/demo")
        assertThat(LocalStoragePaths.resolveDocumentId("1234-5678:Code/app", primary))
            .isEqualTo("/storage/1234-5678/Code/app")
        assertThat(LocalStoragePaths.resolveDocumentId("1234-5678:", primary)).isEqualTo("/storage/1234-5678")
    }

    @Test
    fun sanitizeWorkspaceFolderName_normalizesUnsafeCharacters() {
        assertThat(LocalStoragePaths.sanitizeWorkspaceFolderName("../My Repo (v2)")).isEqualTo("My_Repo__v2")
        assertThat(LocalStoragePaths.sanitizeWorkspaceFolderName("...")).isEqualTo("imported-project")
        assertThat(LocalStoragePaths.sanitizeWorkspaceFolderName("android-app")).isEqualTo("android-app")
    }

    @Test
    fun copyDirectoryToPrivateWorkspace_copiesNestedFilesAndSkipsUnsafeNames() = runBlocking {
        val src = tempFolder.newFolder("shared_src")
        File(src, "gradlew").writeText("#!/bin/sh\necho ok\n")
        val nested = File(src, "src/main").apply { mkdirs() }
        File(nested, "Main.kt").writeText("fun main() {}\n")

        val dst = tempFolder.newFolder("private_dst")
        val result = LocalStoragePaths.copyDirectoryToPrivateWorkspace(src, dst)

        assertThat(result.filesCopied).isEqualTo(2)
        assertThat(result.directoriesCreated).isAtLeast(1)
        assertThat(File(dst, "src/main/Main.kt").readText()).contains("fun main()")
        assertThat(File(dst, "gradlew").canExecute()).isTrue()
    }
}
