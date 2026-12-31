package dev.algospider.agent.terminal.runtime

import com.google.common.truth.Truth.assertThat
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TerminalStoragePolicyTest {

    @get:Rule val tempFolder = TemporaryFolder()

    @Test
    fun resolveStorageBindMappings_resolvesPrimaryAliasAndExcludesWhenDenied() {
        assertThat(
                TerminalStoragePolicy.resolveStorageBindMappings(
                    primaryExternalPath = "/storage/emulated/0",
                    extraVolumePaths = listOf("/storage/1234-ABCD"),
                    storageAllowed = false,
                    canReadHostPath = { true },
                )
            )
            .isEmpty()

        val mappings =
            TerminalStoragePolicy.resolveStorageBindMappings(
                primaryExternalPath = "/storage/emulated/0",
                extraVolumePaths = listOf("/storage/1234-ABCD", "/storage/emulated", "/storage/self"),
                storageAllowed = true,
                canReadHostPath = { true },
            )
        assertThat(mappings)
            .containsExactly(
                ProotBindMapping("/storage/emulated/0", "/sdcard"),
                ProotBindMapping("/storage/emulated/0", "/mnt/sdcard"),
                ProotBindMapping("/storage/emulated/0", "/storage/emulated/0"),
                ProotBindMapping("/storage/emulated/0", "/storage/self/primary"),
                ProotBindMapping("/storage/emulated/0", "/android"),
                ProotBindMapping("/storage/emulated/0", "/home/Android"),
                ProotBindMapping("/storage/1234-ABCD", "/storage/1234-ABCD"),
            )
    }

    @Test
    fun isMountNoexec_parsesRealAndroidProcMounts() {
        val sampleMounts =
            """
            /dev/block/dm-56 /data f2fs rw,lazytime,seclabel,nosuid,nodev,noatime 0 0
            /dev/fuse /storage/emulated fuse rw,lazytime,nosuid,nodev,noexec,noatime,user_id=0,group_id=0 0 0
            /dev/block/vold/public:179,1 /storage/1234-5678 vfat rw,nosuid,nodev,noexec,noatime 0 0
            """
                .trimIndent()

        assertThat(
                TerminalStoragePolicy.isMountNoexec(
                    "/data/user/0/dev.algospider.agent.debug/files/workspaces/app",
                    sampleMounts,
                )
            )
            .isFalse()
        assertThat(TerminalStoragePolicy.isMountNoexec("/storage/emulated/0/Projects/app", sampleMounts)).isTrue()
        assertThat(TerminalStoragePolicy.isMountNoexec("/storage/1234-5678/repo", sampleMounts)).isTrue()
    }

    @Test
    fun sanitizeGuestDnsServers_filtersLoopbackAndProvidesFallback() {
        assertThat(TerminalStoragePolicy.sanitizeGuestDnsServers(emptyList())).containsExactly("8.8.8.8", "1.1.1.1")
        assertThat(
                TerminalStoragePolicy.sanitizeGuestDnsServers(
                    listOf("127.0.0.1", "::1", "192.168.1.1", "2001:4860:4860::8888", "invalid host")
                )
            )
            .containsExactly("192.168.1.1", "2001:4860:4860::8888")
    }

    @Test
    fun diagnoseFailure_classifiesSignal9NoexecSymlinkAndPermissionErrors() {
        val signal9 =
            TerminalStoragePolicy.diagnoseFailure(
                outputText = "[Process completed (signal 9) - press Enter]",
                errorText = "",
                workDirPath = "/data/user/0/app/files/ws",
                hasFullStorage = true,
                exitCode = 137,
            )
        assertThat(signal9?.kind).isEqualTo(TerminalDiagnosticKind.PHANTOM_PROCESS_KILLED)

        val restricted =
            TerminalStoragePolicy.diagnoseFailure(
                outputText = "",
                errorText = "Permission denied",
                workDirPath = "/storage/emulated/0/Android/data/com.other/files",
                hasFullStorage = true,
                exitCode = 1,
            )
        assertThat(restricted?.kind).isEqualTo(TerminalDiagnosticKind.RESTRICTED_ANDROID_DATA)

        val permDenied =
            TerminalStoragePolicy.diagnoseFailure(
                outputText = "",
                errorText = "ls: cannot open directory '.': Permission denied",
                workDirPath = "/storage/emulated/0/Projects/demo",
                hasFullStorage = false,
                exitCode = 2,
            )
        assertThat(permDenied?.kind).isEqualTo(TerminalDiagnosticKind.STORAGE_PERMISSION_DENIED)

        val fuseNoexec =
            TerminalStoragePolicy.diagnoseFailure(
                outputText = "",
                errorText = "bash: ./gradlew: Permission denied",
                workDirPath = "/storage/emulated/0/Projects/demo",
                hasFullStorage = true,
                exitCode = 126,
            )
        assertThat(fuseNoexec?.kind).isEqualTo(TerminalDiagnosticKind.FUSE_NOEXEC)

        val fuseSymlink =
            TerminalStoragePolicy.diagnoseFailure(
                outputText = "",
                errorText = "ln: failed to create symbolic link 'node_modules/a': Operation not permitted",
                workDirPath = "/sdcard/Projects/web",
                hasFullStorage = true,
                exitCode = 1,
            )
        assertThat(fuseSymlink?.kind).isEqualTo(TerminalDiagnosticKind.FUSE_POSIX_UNSUPPORTED)
    }

    @Test
    fun procStubs_buildDynamicStatReflectsRequestedCores() {
        val stat4 = ProcStubs.buildDynamicStat(4)
        assertThat(stat4).contains("cpu3 ")
        assertThat(stat4).doesNotContain("cpu4 ")
        assertThat(ProcStubs.OVERFLOW_UID_GID).isEqualTo("65534\n")
    }

    @Test
    fun moduleRunner_usesShWrapperForSharedNoexecPaths() {
        val privateWs = tempFolder.newFolder("native_ws")
        File(privateWs, "settings.gradle.kts").writeText("include(\":app\")\n")
        File(privateWs, "gradlew").writeText("#!/bin/sh\necho ok\n")
        val targets = ModuleRunner.discoverTargets(privateWs)
        assertThat(targets.first().command).contains("chmod +x ./gradlew && ./gradlew")
        assertThat(TerminalStoragePolicy.isSharedFusePath("/storage/emulated/0/Demo")).isTrue()
        assertThat(TerminalStoragePolicy.isSharedFusePath(privateWs.absolutePath)).isFalse()
    }
}
