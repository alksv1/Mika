package com.wangzan101.mika.cap.phone.shell

/** The caller can supply a single filename. Only the helper chooses the directory. */
internal class DeviceFilePolicy(user: Int, val enabled: Boolean) {
    val root = "/storage/emulated/$user/Download"

    fun allows(name: String, regular: Boolean): Boolean = enabled && regular && name.length in 1..255 &&
        name != "." && name != ".." && name.none { it == '/' || it == '\\' || it.code < 32 }
}
