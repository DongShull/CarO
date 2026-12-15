package io.github.dongshull.caro.platform.log

/** Explicit document selections are never copied to app storage. */
object SessionCredentials {
    @Volatile var mfiKey: ByteArray? = null
    @Volatile var certificate: ByteArray? = null
}
