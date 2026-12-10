package io.github.mangi.eta.systemizer

import org.junit.Assert.assertEquals
import org.junit.Test

class GoogleAppSystemizerInstallerTest {

    @Test
    fun detectRootManagerUsesSuVersionForKernelSu() {
        val manager = GoogleAppSystemizerInstaller.detectRootManager(
            suVersionProbe = RootProbeResult(exitCode = 0, output = "v3.1.0:KernelSU"),
        )

        assertEquals(RootManager.KERNEL_SU, manager)
    }

    @Test
    fun detectRootManagerUsesSuVersionForMagisk() {
        val manager = GoogleAppSystemizerInstaller.detectRootManager(
            suVersionProbe = RootProbeResult(exitCode = 0, output = "30.7:MAGISKSU"),
        )

        assertEquals(RootManager.MAGISK, manager)
    }

    @Test
    fun detectRootManagerReturnsUnsupportedForUnknownSuVersion() {
        val manager = GoogleAppSystemizerInstaller.detectRootManager(
            suVersionProbe = RootProbeResult(exitCode = 0, output = "unknown"),
        )

        assertEquals(RootManager.UNSUPPORTED, manager)
    }

    @Test
    fun buildInstallCommandUsesOfficialCommandForEachSupportedRootManager() {
        val zipPath = "/data/user/0/io.github.mangi.eta/cache/googlequicksearchbox-systemizer.zip"

        assertEquals(
            "magisk --install-module '$zipPath'",
            GoogleAppSystemizerInstaller.buildInstallCommand(RootManager.MAGISK, zipPath),
        )
        assertEquals(
            "ksud module install '$zipPath'",
            GoogleAppSystemizerInstaller.buildInstallCommand(RootManager.KERNEL_SU, zipPath),
        )
    }

    @Test
    fun kernelSuMetamoduleStateRequiresInstalledEnabledMetamoduleWithInstallScript() {
        val ready = setOf(
            "/data/adb/metamodule",
            "/data/adb/metamodule/metainstall.sh",
        )
        assertEquals(
            KernelSuMetamoduleState.READY,
            GoogleAppSystemizerInstaller.kernelSuMetamoduleState(ready),
        )
        assertEquals(
            KernelSuMetamoduleState.MISSING,
            GoogleAppSystemizerInstaller.kernelSuMetamoduleState(emptySet()),
        )
        // 只认精确路径：metamodule 下的子路径不能顶替元模块本身。
        assertEquals(
            KernelSuMetamoduleState.MISSING,
            GoogleAppSystemizerInstaller.kernelSuMetamoduleState(
                setOf("/data/adb/metamodule/metamount.sh"),
            ),
        )
        // 被禁用的元模块不会挂载 system/，装了也不生效。
        assertEquals(
            KernelSuMetamoduleState.UNUSABLE,
            GoogleAppSystemizerInstaller.kernelSuMetamoduleState(ready + "/data/adb/metamodule/disable"),
        )
        // 没有 metainstall.sh 就没有 mark_replace，REPLACE 会退化成目录合并。
        assertEquals(
            KernelSuMetamoduleState.UNUSABLE,
            GoogleAppSystemizerInstaller.kernelSuMetamoduleState(setOf("/data/adb/metamodule")),
        )
    }

    @Test
    fun preflightBlocksKernelSuWithoutUsableMetamodule() {
        assertEquals(
            InstallPreflight.KERNEL_SU_METAMODULE_MISSING,
            GoogleAppSystemizerInstaller.preflight(
                RootManager.KERNEL_SU,
                KernelSuMetamoduleState.MISSING,
            ),
        )
        assertEquals(
            InstallPreflight.KERNEL_SU_METAMODULE_UNUSABLE,
            GoogleAppSystemizerInstaller.preflight(
                RootManager.KERNEL_SU,
                KernelSuMetamoduleState.UNUSABLE,
            ),
        )
        assertEquals(
            InstallPreflight.READY,
            GoogleAppSystemizerInstaller.preflight(
                RootManager.KERNEL_SU,
                KernelSuMetamoduleState.READY,
            ),
        )
        // 元模块是 KernelSU 专属前置，Magisk 不受它影响。
        assertEquals(
            InstallPreflight.READY,
            GoogleAppSystemizerInstaller.preflight(
                RootManager.MAGISK,
                KernelSuMetamoduleState.MISSING,
            ),
        )
    }
}
