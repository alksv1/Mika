package com.wangzan101.mika.backup

import android.content.Context
import java.io.File

/**
 * 这个进程是不是装好后（没升级过）的第一次启动。那时盘上的偏好和文件全是 App 自己写的：
 * 首启就会写的时区、随机 id、内置示例列表、更新检查记录等，没有用户自己的设置，
 * 导入备份覆盖它们不用先问（见 [BackupEngine] 的 freshInstall）。
 *
 * 记号放在 noBackupFilesDir：不进备份、不被导入覆盖。从旧版本升级上来的安装第一次跑到这里时
 * 也没有记号，靠「装好后升级过」排除掉。
 */
object FreshInstall {
    @Volatile
    var firstLaunch = false
        private set

    fun init(context: Context) {
        val marker = File(context.noBackupFilesDir, "launched")
        if (marker.exists()) return
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        firstLaunch = info.firstInstallTime == info.lastUpdateTime
        marker.parentFile?.mkdirs()
        marker.createNewFile()
    }
}
